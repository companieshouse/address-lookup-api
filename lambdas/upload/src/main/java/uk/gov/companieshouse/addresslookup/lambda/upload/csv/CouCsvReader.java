package uk.gov.companieshouse.addresslookup.lambda.upload.csv;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.commons.csv.CSVException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.commons.csv.QuoteMode;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.DatasetCatalog;

/**
 * Streams and validates one COU main CSV, collapsing it to the surviving row per key. The header
 * must equal the pinned catalog header and the manifest's schemaVersion must equal the catalog
 * version, otherwise the release fails SCHEMA_UNSUPPORTED. Every other validation failure raises
 * {@link CouRejectedException}, so nothing is applied.
 *
 * <p>An unquoted empty field parses as null and a quoted empty field stays an empty string, exactly
 * as the FULL load's COPY does (Commons CSV {@code nullString=""}).
 */
public final class CouCsvReader {
    /** OS "Processing COUs" changetypes that end a feature's life: versionavailabletodate is set. */
    private static final Set<String> DELETE_CHANGETYPES =
            Set.of("End Of Life", "Moved To A Different Feature Type");

    /** The OS changetype of a feature's first version */
    public static final String NEW_CHANGETYPE = "New";

    /** The remaining OS changetypes: versionavailabletodate is empty. */
    private static final Set<String> UPSERT_CHANGETYPES =
            Set.of(
                    NEW_CHANGETYPE,
                    "Moved From A Different Feature Type",
                    "Modified Attributes",
                    "Modified Geometry",
                    "Modified Geometry And Attributes");

    private static final Set<String> ALL_CHANGETYPES = union(DELETE_CHANGETYPES, UPSERT_CHANGETYPES);

    private static final String MALFORMED = "not a well-formed UTF-8 CSV";

    private final Dataset dataset;
    private final DatasetCatalog.Table table;
    private final AtomicLong collapsedTotal;
    private final long maxRows;

    /**
     * @param collapsedTotal rows collapsed so far across all datasets of the release
     * @param maxRows the UPLOAD_MAX_ROWS limit on the total collapsed rows of a release
     */
    public CouCsvReader(Dataset dataset, AtomicLong collapsedTotal, long maxRows) {
        this.dataset = dataset;
        this.table = DatasetCatalog.table(dataset);
        this.collapsedTotal = collapsedTotal;
        this.maxRows = maxRows;
    }

    /**
     * Reads the whole CSV and collapses it to one surviving row per key.
     *
     * @param manifestSchemaVersion the dataset's schemaVersion from the release manifest
     * @throws CouRejectedException when the schema is unsupported, the CSV is malformed, a row is
     *      invalid or the release is over the row limit
     * @throws IOException when the input cannot be read; {@link UncheckedIOException} part way through
     */
    public DatasetLoad read(InputStream input, String manifestSchemaVersion)
            throws IOException, CouRejectedException {
        if (!table.version().equals(manifestSchemaVersion))
            throw new CouRejectedException(
                    ReasonCode.SCHEMA_UNSUPPORTED,
                    dataset,
                    "schemaVersion " + manifestSchemaVersion + ", catalog is " + table.version());

        // An unquoted empty field is NULL; a quoted empty field stays "", matching what the FULL's
        // COPY loads (ALL_NON_NULL keeps the parser's quoting information). The first record is the
        // header, read by the parser so it can be compared with the pinned catalog header.
        var format =
                CSVFormat.DEFAULT.builder()
                        .setNullString("")
                        .setQuoteMode(QuoteMode.ALL_NON_NULL)
                        .setHeader()
                        .setSkipHeaderRecord(true)
                        .get();
        try (CSVParser parser = open(input, format)) {
            List<String> header = parser.getHeaderNames();
            requireHeader(header);
            Columns columns = Columns.of(header, table.key());

            var collapsed = new LinkedHashMap<Long, CollapsedRow>();
            var superseded = new HashMap<Long, Set<Instant>>();
            long rawRows = 0;
            for (CSVRecord row : parser) {
                rawRows++;
                collapse(row, columns, collapsed, superseded);
                checkLimit(collapsed.size(), rawRows);
            }
            checkLimit(collapsed.size(), rawRows);
            collapsedTotal.addAndGet(collapsed.size());
            return new DatasetLoad(dataset, DatasetLoad.mainFileName(dataset), rawRows, collapsed);
        } catch (CharacterCodingException | CSVException e) {
            throw invalid(MALFORMED, e);
        } catch (UncheckedIOException e) {
            // Iterating the parser wraps its IOExceptions. Only a malformed file rejects the release.
            // An S3 read failure must stay an error, because the next run may succeed.
            if (e.getCause() instanceof CharacterCodingException || e.getCause() instanceof CSVException)
                throw invalid(MALFORMED, e);
            throw e;
        }
    }

    private CSVParser open(InputStream input, CSVFormat format) throws IOException, CouRejectedException {
        // A new decoder reports bytes that are not UTF-8, as COPY does; passing the Charset itself
        // would silently replace them with U+FFFD.
        var reader = new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder());
        try {
            return CSVParser.parse(reader, format);
        } catch (IllegalArgumentException e) {
            // Commons CSV refuses a header with an empty name before it can be compared.
            throw new CouRejectedException(ReasonCode.SCHEMA_UNSUPPORTED, dataset, "unusable CSV header", e);
        }
    }

    /** The positions of every column the reader needs, resolved once from the pinned header. */
    private record Columns(
            int width,
            int key,
            int fromDate,
            int toDate,
            int changetype,
            List<String> carried,
            List<Integer> carriedPositions) {
        static Columns of(List<String> header, String keyColumn) {
            var index = new LinkedHashMap<String, Integer>();
            for (int i = 0; i < header.size(); i++)
                index.put(header.get(i), i);

            // Geometry is rebuilt from the coordinate columns, so it is never carried or bound.
            List<String> carried = header.stream().filter(name -> !name.equals("geometry")).toList();
            var positions = new ArrayList<Integer>(carried.size());
            for (int i = 0; i < carried.size(); i++)
                positions.add(required(index, carried.get(i)));

            return new Columns(
                    header.size(),
                    required(index, keyColumn),
                    required(index, "versionavailablefromdate"),
                    optional(index, "versionavailabletodate"),
                    required(index, "changetype"),
                    carried,
                    List.copyOf(positions));
        }
    }

    /**
     * Collapses one raw row onto the surviving row of its key, rejecting rows that cannot apply.
     *
     * @param superseded the other dates seen per key, so a duplicate is caught even when a later
     *      version of the key has replaced the first row with that date
     */
    private void collapse(
            CSVRecord row, Columns columns, Map<Long, CollapsedRow> collapsed, Map<Long, Set<Instant>> superseded)
            throws CouRejectedException {
        // COPY rejects a row with missing or extra fields; reading it would turn the gap into NULLs.
        if (row.size() != columns.width())
            throw invalid(
                    "row " + row.getRecordNumber() + ": " + row.size() + " fields, header has " + columns.width());
        long key = parseKey(row, columns.key());
        Instant fromDate = parseTimestamp(row, columns.fromDate(), "versionavailablefromdate");
        Instant toDate =
                columns.toDate() < 0
                        ? null
                        : parseOptionalTimestamp(row, columns.toDate(), "versionavailabletodate");
        // field() with required=true has already rejected a null or blank changetype.
        String changetype = field(row, columns.changetype(), "changetype", true);
        if (!ALL_CHANGETYPES.contains(changetype))
            throw invalid("row " + row.getRecordNumber() + ": unknown changetype");
        Operation operation = classify(changetype, toDate != null, row);

        String[] values = new String[columns.carried().size()];
        for (int i = 0; i < columns.carried().size(); i++) {
            int position = columns.carriedPositions().get(i);
            values[i] = row.isSet(position) ? row.get(position) : null;
        }
        byte[] encoded;

        try {
            encoded = RowCodec.encode(values);
        } catch (IllegalArgumentException e) {
            throw invalid("row " + row.getRecordNumber() + ": " + e.getMessage(), e);
        }

        // A null result means this was the key's first row: there is no surviving row to merge into yet.
        var existing = collapsed.putIfAbsent(key, new CollapsedRow(fromDate, operation, changetype, encoded));
        if (existing == null)
            return;

        Set<Instant> otherDates = superseded.computeIfAbsent(key, k -> new HashSet<>());

        if (existing.fromDate().equals(fromDate) || otherDates.contains(fromDate))
            throw invalid(
                    "row " + row.getRecordNumber() + ": duplicate versionavailablefromdate for key " + key);
        if (fromDate.isAfter(existing.fromDate())) {
            otherDates.add(existing.fromDate());
            collapsed.put(key, new CollapsedRow(fromDate, operation, changetype, encoded));
        } else {
            otherDates.add(fromDate);
        }
    }

    private void requireHeader(List<String> header) throws CouRejectedException {
        List<String> expected = table.columns().stream().map(DatasetCatalog.Column::name).toList();
        if (!expected.equals(header))
            throw new CouRejectedException(
                    ReasonCode.SCHEMA_UNSUPPORTED, dataset, "CSV header does not match the catalog");
    }

    private Operation classify(String changetype, boolean hasToDate, CSVRecord row) throws CouRejectedException {
        if (hasToDate) {
            if (!DELETE_CHANGETYPES.contains(changetype))
                throw invalid(
                        "row "
                                + row.getRecordNumber()
                                + ": changetype "
                                + changetype
                                + " must not have versionavailabletodate");
            return Operation.DELETE;
        }
        if (!UPSERT_CHANGETYPES.contains(changetype))
            throw invalid(
                    "row "
                            + row.getRecordNumber()
                            + ": changetype "
                            + changetype
                            + " requires versionavailabletodate");
        return Operation.UPSERT;
    }

    private void checkLimit(int datasetCollapsed, long rawRows) throws CouRejectedException {
        if (collapsedTotal.get() + datasetCollapsed > maxRows)
            throw new CouRejectedException(
                    ReasonCode.COU_TOO_LARGE,
                    dataset,
                    "more than " + maxRows + " collapsed rows after " + rawRows + " raw rows");
    }

    private long parseKey(CSVRecord row, int index) throws CouRejectedException {
        String value = field(row, index, table.key(), true);
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw invalid("row " + row.getRecordNumber() + ": non-numeric " + table.key(), e);
        }
    }

    private Instant parseTimestamp(CSVRecord row, int index, String column) throws CouRejectedException {
        return toInstant(row, column, field(row, index, column, true));
    }

    private Instant parseOptionalTimestamp(CSVRecord row, int index, String column) throws CouRejectedException {
        String value = field(row, index, column, false);
        return value == null ? null : toInstant(row, column, value);
    }

    private Instant toInstant(CSVRecord row, String column, String value) throws CouRejectedException {
        try {
            return Timestamps.parse(value);
        } catch (DateTimeParseException e) {
            throw invalid("row " + row.getRecordNumber() + ": unparsable " + column, e);
        }
    }

    private String field(CSVRecord row, int index, String column, boolean required) throws CouRejectedException {
        if (index >= row.size() || !row.isSet(index)) {
            if (required)
                throw invalid("row missing " + column);
            return null;
        }
        String value = row.get(index);
        if (required && (value == null || value.isBlank()))
            throw invalid("row has empty " + column);
        return value;
    }

    private static int required(LinkedHashMap<String, Integer> index, String column) {
        Integer position = index.get(column);
        if (position == null)
            throw new IllegalStateException("Catalog column missing from header: " + column);
        return position;
    }

    private static int optional(LinkedHashMap<String, Integer> index, String column) {
        return index.getOrDefault(column, -1);
    }

    private CouRejectedException invalid(String detail) {
        return new CouRejectedException(ReasonCode.INVALID_COU, dataset, detail);
    }

    private CouRejectedException invalid(String detail, Exception cause) {
        return new CouRejectedException(ReasonCode.INVALID_COU, dataset, detail, cause);
    }

    private static Set<String> union(Set<String> first, Set<String> second) {
        var all = new HashSet<>(first);
        all.addAll(second);
        return Set.copyOf(all);
    }
}
