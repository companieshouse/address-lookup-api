package uk.gov.companieshouse.addresslookup.lambda.upload.apply;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.CollapsedRow;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.CouCsvReader;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.CouRejectedException;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.RowCodec;

/**
 * Writes one COU dataset to its active table inside the caller's transaction: deletes by key in
 * chunks, then multi-row upserts that rebuild the geometry from the coordinate columns and stamp the
 * release id. A value the column cannot take raises {@link CouRejectedException} with INVALID_COU,
 * naming the key and column but never the value; a data exception the database still raises is
 * INVALID_COU too, carrying only its SQLState.
 *
 * <p>Not thread-safe: one instance per table per transaction.
 */
final class TableWriter {
    /** PostgreSQL's Bind message counts parameters in an Int16, so one statement binds at most this many. */
    static final int MAX_BIND_PARAMETERS = 65_535;

    /**
     * Keys per DELETE. The key array is one bind parameter, so the bind limit does not apply; the
     * chunk only bounds the size of a single statement.
     */
    static final int DELETE_CHUNK_SIZE = 10_000;

    private static final String GEOMETRY = "geometry";
    private static final String RELEASE_ID = "release_id";
    private static final String DATA_EXCEPTION_CLASS = "22";
    private static final String NOT_NULL_VIOLATION = "23502";

    /** What one upsert pass did: rows genuinely inserted, and "New" rows that already existed. */
    record UpsertCounts(long inserted, long newAlreadyPresent) {
        static final UpsertCounts NONE = new UpsertCounts(0, 0);

        UpsertCounts plus(UpsertCounts other) {
            return new UpsertCounts(inserted + other.inserted, newAlreadyPresent + other.newAlreadyPresent);
        }
    }

    /** How one table column takes its value; {@code valueIndex} points into the decoded CSV row. */
    private record Step(TableSchema.Column column, Kind kind, int valueIndex) {
        enum Kind {
            CSV,
            GEOMETRY,
            RELEASE_ID
        }
    }

    private final Connection connection;
    private final TableSchema schema;
    private final int upsertChunkSize;
    private final List<Step> steps;
    private final int carriedCount;
    private final String xColumn;
    private final String yColumn;
    private final int xIndex;
    private final int yIndex;
    private final String fullChunkUpsertSql;

    /**
     * @param batchSize the configured rows per upsert statement, capped further so that one
     *     statement never exceeds {@link #MAX_BIND_PARAMETERS}
     */
    TableWriter(Connection connection, TableSchema schema, int batchSize) {
        if (batchSize <= 0)
            throw new IllegalArgumentException("Batch size must be positive");
        this.connection = connection;
        this.schema = schema;

        // The encoded rows carry every CSV column except geometry, in header order. TableSchema has
        // already proved the table columns are the header plus release_id, in the same order.
        List<String> carried =
                schema.columns().stream()
                        .map(TableSchema.Column::name)
                        .filter(name -> !name.equals(GEOMETRY) && !name.equals(RELEASE_ID))
                        .toList();
        this.carriedCount = carried.size();
        this.steps = steps(schema, carried);
        boolean british = schema.srid() == TableSchema.SRID_OS_GB;
        this.xColumn = british ? "easting" : "longitude";
        this.yColumn = british ? "northing" : "latitude";
        this.xIndex = carried.indexOf(xColumn);
        this.yIndex = carried.indexOf(yColumn);
        if (xIndex < 0 || yIndex < 0)
            throw new IllegalStateException("Coordinate columns missing from " + schema.table());

        this.upsertChunkSize = Math.clamp(MAX_BIND_PARAMETERS / parametersPerRow(steps), 1, batchSize);
        this.fullChunkUpsertSql = upsertSql(upsertChunkSize);
    }

    /** @return the rows actually deleted, which is fewer than the keys when some were absent */
    long delete(List<Long> keys) throws SQLException {
        if (keys.isEmpty())
            return 0;
        // Both identifiers were validated as plain SQL names when the schema was loaded.
        String sql = "DELETE FROM " + schema.table() + " WHERE " + quoted(schema.keyColumn()) + " = ANY(?)";
        long deleted = 0;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int start = 0; start < keys.size(); start += DELETE_CHUNK_SIZE) {
                List<Long> chunk = keys.subList(start, Math.min(start + DELETE_CHUNK_SIZE, keys.size()));
                Array array = connection.createArrayOf("bigint", chunk.toArray(Long[]::new));
                try {
                    statement.setArray(1, array);
                    deleted += statement.executeUpdate();
                } finally {
                    array.free();
                }
            }
        }
        return deleted;
    }

    UpsertCounts upsert(List<Map.Entry<Long, CollapsedRow>> rows, String releaseId)
            throws SQLException, CouRejectedException {
        UpsertCounts total = UpsertCounts.NONE;
        for (int start = 0; start < rows.size(); start += upsertChunkSize) {
            var chunk = rows.subList(start, Math.min(start + upsertChunkSize, rows.size()));
            total = total.plus(upsertChunk(chunk, releaseId));
        }
        return total;
    }

    private UpsertCounts upsertChunk(List<Map.Entry<Long, CollapsedRow>> chunk, String releaseId)
            throws SQLException, CouRejectedException {
        String sql = chunk.size() == upsertChunkSize ? fullChunkUpsertSql : upsertSql(chunk.size());
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int parameter = 1;
            for (var entry : chunk)
                parameter = bindRow(statement, parameter, entry.getKey(), entry.getValue(), releaseId);
            return counts(statement, newKeys(chunk));
        } catch (SQLException e) {
            throw rejectedIfDataError(e);
        }
    }

    /** Binds one row's parameters from {@code first}; returns the next free parameter index. */
    private int bindRow(PreparedStatement statement, int first, long key, CollapsedRow row, String releaseId)
            throws SQLException, CouRejectedException {
        String[] values = RowCodec.decode(row.encoded(), carriedCount);
        int parameter = first;
        for (Step step : steps) {
            switch (step.kind()) {
                case CSV -> {
                    TableSchema.Column column = step.column();
                    String value = values[step.valueIndex()];
                    int index = parameter;
                    bindOrReject(key, column.name(), () -> ColumnBinder.bind(statement, index, value, column));
                    parameter++;
                }
                case GEOMETRY -> {
                    int x = parameter;
                    boolean required = step.column().notNull();
                    bindOrReject(
                            key, xColumn, () -> ColumnBinder.bindCoordinate(statement, x, values[xIndex], required));
                    bindOrReject(
                            key, yColumn, () -> ColumnBinder.bindCoordinate(statement, x + 1, values[yIndex], required));
                    parameter += 2;
                }
                case RELEASE_ID -> statement.setString(parameter++, releaseId);
            }
        }
        return parameter;
    }

    @FunctionalInterface
    private interface Binding {
        void bind() throws SQLException;
    }

    /** The key is a UPRN or UDPRN, not personal data; the value is never included. */
    private void bindOrReject(long key, String column, Binding binding) throws SQLException, CouRejectedException {
        try {
            binding.bind();
        } catch (IllegalArgumentException e) {
            throw new CouRejectedException(
                    ReasonCode.INVALID_COU,
                    schema.dataset(),
                    "key " + key + ": column " + column + " is " + e.getMessage(),
                    e);
        }
    }

    private static Set<Long> newKeys(List<Map.Entry<Long, CollapsedRow>> chunk) {
        var keys = new HashSet<Long>();
        for (var entry : chunk) {
            if (CouCsvReader.NEW_CHANGETYPE.equals(entry.getValue().changetype()))
                keys.add(entry.getKey());
        }
        return keys;
    }

    private static UpsertCounts counts(PreparedStatement statement, Set<Long> newKeys) throws SQLException {
        long inserted = 0;
        long newAlreadyPresent = 0;
        try (ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                // old is NULL only for a row the conflict did not find: a genuine insert.
                if (rows.getBoolean("inserted"))
                    inserted++;
                else if (newKeys.contains(rows.getLong(1)))
                    newAlreadyPresent++;
            }
        }
        return new UpsertCounts(inserted, newAlreadyPresent);
    }

    /**
     * Turns a value the table refuses into a bad-COU rejection; returns any other failure unchanged
     * for the caller to rethrow as an infrastructure error.
     */
    private SQLException rejectedIfDataError(SQLException e) throws CouRejectedException {
        String state = e.getSQLState();
        if (state != null && (state.startsWith(DATA_EXCEPTION_CLASS) || state.equals(NOT_NULL_VIOLATION))) {
            // The driver message can quote the offending value, so only the SQLState is kept.
            throw new CouRejectedException(
                    ReasonCode.INVALID_COU,
                    schema.dataset(),
                    schema.table() + " rejected a row (SQLState " + state + ")",
                    e);
        }
        return e;
    }

    private static List<Step> steps(TableSchema schema, List<String> carried) {
        var steps = new ArrayList<Step>(schema.columns().size());
        for (TableSchema.Column column : schema.columns()) {
            Step step =
                    switch (column.name()) {
                        case GEOMETRY -> new Step(column, Step.Kind.GEOMETRY, -1);
                        case RELEASE_ID -> new Step(column, Step.Kind.RELEASE_ID, -1);
                        default -> new Step(column, Step.Kind.CSV, carried.indexOf(column.name()));
                    };
            steps.add(step);
        }
        return List.copyOf(steps);
    }

    private static int parametersPerRow(List<Step> steps) {
        return steps.stream().mapToInt(step -> step.kind() == Step.Kind.GEOMETRY ? 2 : 1).sum();
    }

    private String upsertSql(int rowCount) {
        var sql = new StringBuilder("INSERT INTO ").append(schema.table()).append(" (");
        sql.append(String.join(",", steps.stream().map(step -> quoted(step.column().name())).toList()));
        sql.append(") VALUES ");
        // Geometry is built here from the coordinates, never parsed from the CSV column.
        String row =
                "("
                        + String.join(
                                ",",
                                steps.stream()
                                        .map(step -> step.kind() == Step.Kind.GEOMETRY
                                                ? "ST_SetSRID(ST_MakePoint(?, ?), " + schema.srid() + ")"
                                                : "?")
                                        .toList())
                        + ")";
        for (int r = 0; r < rowCount; r++)
            sql.append(r == 0 ? "" : ", ").append(row);
        sql.append(" ON CONFLICT (").append(schema.keyColumn()).append(") DO UPDATE SET ");
        sql.append(
                String.join(
                        ",",
                        steps.stream()
                                .map(step -> step.column().name())
                                .filter(name -> !name.equals(schema.keyColumn()))
                                .map(name -> quoted(name) + "=EXCLUDED." + quoted(name))
                                .toList()));
        // PostgreSQL 18 RETURNING old: documented, unlike the xmax = 0 idiom it replaces.
        sql.append(" RETURNING ")
                .append(schema.keyColumn())
                .append(", (old.")
                .append(schema.keyColumn())
                .append(" IS NULL) AS inserted");
        return sql.toString();
    }

    private static String quoted(String identifier) {
        return '"' + identifier + '"';
    }
}
