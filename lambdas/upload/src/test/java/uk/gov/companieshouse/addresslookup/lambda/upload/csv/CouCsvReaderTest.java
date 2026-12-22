package uk.gov.companieshouse.addresslookup.lambda.upload.csv;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static uk.gov.companieshouse.addresslookup.lambda.upload.csv.CouCsvReader.NEW_CHANGETYPE;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.DatasetCatalog;

final class CouCsvReaderTest {
    private static final Dataset DATASET = Dataset.ADD_GB_BUILTADDRESS;
    private static final DatasetCatalog.Table TABLE = DatasetCatalog.table(DATASET);
    private static final String SCHEMA_VERSION = TABLE.version();
    private static final List<String> HEADER = List.of(TABLE.header().split(","));
    private static final int DESCRIPTION = HEADER.indexOf("description");

    private final AtomicLong collapsedTotal = new AtomicLong();

    @Test
    void singleUpsertRowSurvives() throws Exception {
        var load = read(100L, "2026-11-30 01:00:00", "", NEW_CHANGETYPE);
        assertEquals(1, load.rawRows());
        assertEquals(1, load.collapsed().size());
        var survivor = load.collapsed().get(100L);
        assertEquals(Operation.UPSERT, survivor.operation());
        assertEquals(NEW_CHANGETYPE, survivor.changetype());
        assertEquals(Instant.parse("2026-11-30T01:00:00Z"), survivor.fromDate());
    }

    @Test
    void schemaVersionMismatchIsUnsupported() {
        var content = csv(row(1L, from(), "", NEW_CHANGETYPE));
        var e = assertThrows(CouRejectedException.class, () -> readCsv("9.9", content));
        assertEquals(ReasonCode.SCHEMA_UNSUPPORTED, e.reasonCode());
    }

    @Test
    void headerMismatchIsUnsupported() {
        var header = new ArrayList<>(HEADER);
        header.set(DESCRIPTION, "renamed");
        var content = csv(header, row(1L, from(), "", NEW_CHANGETYPE));
        var e = assertThrows(CouRejectedException.class, () -> readCsv(SCHEMA_VERSION, content));
        assertEquals(ReasonCode.SCHEMA_UNSUPPORTED, e.reasonCode());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rejectedRows")
    void malformedRowIsRejected(String description, String content, ReasonCode expected) {
        var e = assertThrows(CouRejectedException.class, () -> readCsv(SCHEMA_VERSION, content));
        assertEquals(expected, e.reasonCode(), description);
    }

    static Stream<Arguments> rejectedRows() {
        return Stream.of(
                Arguments.of("unknown changetype", csv(row(1L, from(), "", "Repainted")), ReasonCode.INVALID_COU),
                Arguments.of("missing key", csv(row(null, from(), "", NEW_CHANGETYPE)), ReasonCode.INVALID_COU),
                Arguments.of("non-numeric key", csv(row("abc", from(), "", NEW_CHANGETYPE)), ReasonCode.INVALID_COU),
                Arguments.of("unparsable fromDate", csv(row(1L, "yesterday", "", NEW_CHANGETYPE)), ReasonCode.INVALID_COU),
                Arguments.of(
                        "duplicate key and date",
                        csv(row(1L, from(), "", NEW_CHANGETYPE), row(1L, from(), "", "Modified Attributes")),
                        ReasonCode.INVALID_COU),
                Arguments.of(
                        "duplicate key and date behind a later version",
                        csv(
                                row(1L, "2026-11-28 00:00:00", "", NEW_CHANGETYPE),
                                row(1L, "2026-11-29 00:00:00", "", "Modified Attributes"),
                                row(1L, "2026-11-28 00:00:00", "", "Modified Geometry")),

                        ReasonCode.INVALID_COU),
                Arguments.of(
                        "Duplicate older key and date",
                        csv(
                                row(1L, "2026-11-29 00:00:00", "", "Modified Attributes"),
                                row(1L, "2026-11-28 00:00:00", "", NEW_CHANGETYPE),
                                row(1L, "2026-11-28 00:00:00", "", "Modified Geometry")),
                        ReasonCode.INVALID_COU),
                Arguments.of(
                        "field longer than the row encoding allows",
                        csv(row(1L, from(), "", NEW_CHANGETYPE, Map.of("description", "x".repeat(70_000)))),
                        ReasonCode.INVALID_COU),
                Arguments.of(
                        "row missing its trailing field",
                        csv(withoutLastField(row(1L, from(), "", "New"))),
                        ReasonCode.INVALID_COU),
                Arguments.of(
                        "row with an extra field",
                        csv(row(1L, from(), "", "New") + ",extra"),
                        ReasonCode.INVALID_COU),
                Arguments.of(
                        "toDate on upsert changetype",
                        csv(row(1L, from(), "2026-12-01 00:00:00", NEW_CHANGETYPE)),
                        ReasonCode.INVALID_COU),
                Arguments.of(
                        "delete changetype without toDate",
                        csv(row(1L, from(), "", "End Of Life")),
                        ReasonCode.INVALID_COU),
                Arguments.of(
                        "text after a closing quote",
                        csv(row(1L, from(), "", NEW_CHANGETYPE, Map.of("description", "\"abc\"def"))),
                        ReasonCode.INVALID_COU),
                Arguments.of(
                        "unterminated quote",
                        csv(row(1L, from(), "", NEW_CHANGETYPE, Map.of("description", "\"abc"))),
                        ReasonCode.INVALID_COU),
                Arguments.of(
                        "header with a trailing empty name",
                        String.join(",", HEADER) + ",\n" + row(1L, from(), "", NEW_CHANGETYPE) + ",\n",
                        ReasonCode.SCHEMA_UNSUPPORTED));
    }

    @Test
    void bytesThatAreNotUtf8AreRejectedInsteadOfReplaced() {
        var content = csv(row(1L, from(), "", NEW_CHANGETYPE, Map.of("description", "Caf\u00e9")));
        var latin1 = new ByteArrayInputStream(content.getBytes(StandardCharsets.ISO_8859_1));
        var reader = new CouCsvReader(DATASET, collapsedTotal, 1_000_000);

        var e = assertThrows(CouRejectedException.class, () -> reader.read(latin1, SCHEMA_VERSION));

        assertEquals(ReasonCode.INVALID_COU, e.reasonCode());
    }

    @Test
    void aReadFailureIsNotReportedAsAnInvalidRelease() {
        var failure = new IOException("connection reset");
        var broken =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw failure;
                    }
                };
        var content = csv(row(1L, from(), "", NEW_CHANGETYPE));
        var input = new SequenceInputStream(stream(content), broken);
        var reader = new CouCsvReader(DATASET, collapsedTotal, 1_000_000);

        var e = assertThrows(UncheckedIOException.class, () -> reader.read(input, SCHEMA_VERSION));

        assertSame(failure, e.getCause());
    }

    @Test
    void multipleEditsCollapseToLatest() throws Exception {
        var load =
                readCsv(
                        SCHEMA_VERSION,
                        csv(
                                row(1L, "2026-11-28 00:00:00", "", NEW_CHANGETYPE),
                                row(1L, "2026-11-29 00:00:00", "", "Modified Attributes"),
                                row(1L, "2026-11-30 00:00:00", "2026-12-01 00:00:00", "End Of Life")));
        assertEquals(3, load.rawRows());
        assertEquals(1, load.collapsed().size());
        var survivor = load.collapsed().get(1L);
        assertEquals(Operation.DELETE, survivor.operation());
        assertEquals("End Of Life", survivor.changetype());
        assertEquals(Instant.parse("2026-11-30T00:00:00Z"), survivor.fromDate());
        assertEquals(1, load.deleteCount());
        assertEquals(0, load.upsertCount());
    }

    @Test
    void latestEditMovedToADifferentFeatureTypeIsADelete() throws Exception {
        var load =
                readCsv(
                        SCHEMA_VERSION,
                        csv(
                                row(1L, "2026-11-29 00:00:00", "", "Modified Attributes"),
                                row(
                                        1L,
                                        "2026-11-30 00:00:00",
                                        "2026-12-01 00:00:00",
                                        "Moved To A Different Feature Type")));
        var survivor = load.collapsed().get(1L);
        assertEquals(Operation.DELETE, survivor.operation());
        assertEquals("Moved To A Different Feature Type", survivor.changetype());
        assertEquals(1, load.deleteCount());
        assertEquals(0, load.upsertCount());
    }

    @Test
    void olderEditDoesNotReplaceLatest() throws Exception {
        var load =
                readCsv(
                        SCHEMA_VERSION,
                        csv(
                                row(1L, "2026-11-30 00:00:00", "", "Modified Geometry"),
                                row(1L, "2026-11-29 00:00:00", "", NEW_CHANGETYPE)));
        var survivor = load.collapsed().get(1L);
        assertEquals("Modified Geometry", survivor.changetype());
        assertEquals(Instant.parse("2026-11-30T00:00:00Z"), survivor.fromDate());
    }

    @Test
    void rawCountDiffersFromCollapsedCount() throws Exception {
        var load =
                readCsv(
                        SCHEMA_VERSION,
                        csv(
                                row(1L, "2026-11-28 00:00:00", "", NEW_CHANGETYPE),
                                row(2L, "2026-11-28 00:00:00", "", NEW_CHANGETYPE),
                                row(1L, "2026-11-29 00:00:00", "", "Modified Attributes"),
                                row(3L, "2026-11-29 00:00:00", "", NEW_CHANGETYPE),
                                row(2L, "2026-11-30 00:00:00", "2026-12-01 00:00:00", "End Of Life")));
        assertEquals(5, load.rawRows());
        assertEquals(3, load.collapsed().size());
        assertEquals(2, load.upsertCount());
        assertEquals(1, load.deleteCount());
    }

    @Test
    void rowLimitRejectsOversizedRelease() {
        var reader = new CouCsvReader(DATASET, collapsedTotal, 2);
        var input =
                stream(
                        csv(
                                row(1L, from(), "", NEW_CHANGETYPE),
                                row(2L, from(), "", NEW_CHANGETYPE),
                                row(3L, from(), "", NEW_CHANGETYPE)));
        var e = assertThrows(CouRejectedException.class, () -> reader.read(input, SCHEMA_VERSION));
        assertEquals(ReasonCode.COU_TOO_LARGE, e.reasonCode());
    }

    @Test
    void rowLimitCountsAcrossDatasets() {
        collapsedTotal.addAndGet(4);
        var reader = new CouCsvReader(DATASET, collapsedTotal, 5);
        var input = stream(csv(row(1L, from(), "", NEW_CHANGETYPE), row(2L, from(), "", NEW_CHANGETYPE)));
        var e = assertThrows(CouRejectedException.class, () -> reader.read(input, SCHEMA_VERSION));
        assertEquals(ReasonCode.COU_TOO_LARGE, e.reasonCode());
    }

    @Test
    void collapsedTotalAccumulates() throws Exception {
        read(1L, from(), "", NEW_CHANGETYPE);
        read(2L, from(), "", NEW_CHANGETYPE);
        assertEquals(2, collapsedTotal.get());
    }

    @Test
    void unquotedEmptyIsNullAndQuotedEmptyIsEmptyString() throws Exception {
        // Geometry sits after description in the header, so carried indices match header indices here.
        var load = read(1L, from(), "", NEW_CHANGETYPE, Map.of("description", ""));
        var values = RowCodec.decode(load.collapsed().get(1L).encoded(), HEADER.size() - 1);
        assertNull(values[DESCRIPTION]);
        var quoted = read(1L, from(), "", NEW_CHANGETYPE, Map.of("description", "\"\""));
        var quotedValues = RowCodec.decode(quoted.collapsed().get(1L).encoded(), HEADER.size() - 1);
        assertEquals("", quotedValues[DESCRIPTION]);
    }

    private DatasetLoad read(Object key, Object fromDate, Object toDate, Object changetype)
            throws Exception {
        return readCsv(SCHEMA_VERSION, csv(row(key, fromDate, toDate, changetype)));
    }

    private DatasetLoad read(
            Object key, Object fromDate, Object toDate, Object changetype, Map<String, String> overrides)
            throws Exception {
        return readCsv(SCHEMA_VERSION, csv(row(key, fromDate, toDate, changetype, overrides)));
    }

    private DatasetLoad readCsv(String schemaVersion, String content) throws Exception {
        return new CouCsvReader(DATASET, collapsedTotal, 1_000_000)
                .read(stream(content), schemaVersion);
    }

    private static InputStream stream(String content) {
        return new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
    }

    private static String from() {
        return "2026-11-30 00:00:00";
    }

    /**
     * One CSV row: defaults for every column, overridden by the given key/from/to/changetype cells.
     */
    private static String row(Object key, Object fromDate, Object toDate, Object changetype) {
        return row(key, fromDate, toDate, changetype, Map.of());
    }

    private static String row(Object key, Object fromDate, Object toDate, Object changetype, Map<String, String> overrides) {
        var cells = new LinkedHashMap<String, String>();
        for (var column : HEADER) {
            cells.put(column, "");
        }
        cells.put(TABLE.key(), key == null ? "" : String.valueOf(key));
        cells.put("versionavailablefromdate", String.valueOf(fromDate));
        cells.put("versionavailabletodate", String.valueOf(toDate));
        cells.put("changetype", String.valueOf(changetype));
        cells.putAll(overrides);
        var values = new ArrayList<String>(HEADER.size());
        for (var column : HEADER) {
            values.add(cells.getOrDefault(column, ""));
        }
        return String.join(",", values);
    }

    private static String withoutLastField(String row) {
        return row.substring(0, row.lastIndexOf(','));
    }

    private static String csv(String... rows) {
        return csv(HEADER, rows);
    }

    private static String csv(List<String> header, String... rows) {
        return String.join(",", header) + "\n" + String.join("\n", List.of(rows)) + "\n";
    }
}
