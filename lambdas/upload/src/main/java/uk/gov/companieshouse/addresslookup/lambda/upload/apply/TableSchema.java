package uk.gov.companieshouse.addresslookup.lambda.upload.apply;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.DatasetCatalog;

/**
 * One active table's real columns and types, read from {@code pg_attribute}, because the catalog
 * types differ from the table DDL in places (for example versiondate is timestamp(0) in
 * catalog.json but date in the table). Every bound value is cast to the real column type. The
 * geometry SRID comes from {@code geometry_columns}, matching build_full_geometry (V2026.005).
 */
public record TableSchema(Dataset dataset, String table, String keyColumn, int srid, List<Column> columns) {
    /** OS Great Britain grid, used by the GB datasets. */
    public static final int SRID_OS_GB = 27700;
    /** OS Northern Ireland grid, used by the ISL datasets. */
    public static final int SRID_OS_NI = 4258;

    /**
     * Table and column names are interpolated into the writer's SQL, so every identifier entering
     * this type must be a plain lowercase name, optionally schema-qualified: nothing else can break
     * out of its SQL position.
     */
    private static final Pattern IDENTIFIER_PART = Pattern.compile("[a-z_][a-z0-9_]*");

    /** @param notNull whether the column is NOT NULL, so a missing value is rejected before the insert */
    public record Column(String name, String type, boolean notNull) {}

    public TableSchema {
        requireSqlIdentifier(table, "table");
        requireSqlIdentifier(keyColumn, "key column");
        for (Column column : columns)
            requireSqlIdentifier(column.name(), "column");
    }

    private static void requireSqlIdentifier(String identifier, String what) {
        for (String part : identifier.split("\\.", -1))
            if (!IDENTIFIER_PART.matcher(part).matches())
                throw new IllegalStateException("Unsafe " + what + " for SQL interpolation: " + identifier);
    }

    /**
     * Reads the dataset's active table from the database and checks it against the pinned catalog.
     *
     * @throws IllegalStateException when the table differs from the catalog or its geometry SRID is
     *      missing or unsupported
     */
    public static TableSchema load(Connection connection, Dataset dataset) throws SQLException {
        DatasetCatalog.Table catalog = DatasetCatalog.table(dataset);
        String table = "os_data." + catalog.physical();

        var columns = new ArrayList<Column>();
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "SELECT a.attname, format_type(a.atttypid, a.atttypmod) AS type, a.attnotnull"
                                + " FROM pg_attribute a"
                                + " WHERE a.attrelid = ?::regclass AND a.attnum > 0"
                                + " AND NOT a.attisdropped ORDER BY a.attnum")) {
            statement.setString(1, table);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next())
                    columns.add(
                            new Column(
                                    rows.getString("attname"), rows.getString("type"), rows.getBoolean("attnotnull")));
            }
        }

        // The CSV header (the catalog) must equal the table columns apart from release_id, exactly
        // as the FULL load's header match does; anything else is schema drift, not a bad COU.
        var tableNames = columns.stream().map(Column::name).toList();
        var expected = new ArrayList<>(catalog.columns().stream().map(DatasetCatalog.Column::name).toList());
        expected.add("release_id");
        if (!expected.equals(tableNames))
            throw new IllegalStateException(
                    "Table " + table + " does not match the pinned catalog (schema drift)");

        int srid;
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "SELECT srid FROM public.geometry_columns"
                                + " WHERE f_table_schema = 'os_data' AND f_table_name = ?"
                                + " AND f_geometry_column = 'geometry'")) {
            statement.setString(1, catalog.physical());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next())
                    throw new IllegalStateException("No geometry SRID recorded for " + table);
                srid = rows.getInt("srid");
            }
        }
        if (srid != SRID_OS_GB && srid != SRID_OS_NI)
            throw new IllegalStateException("Unsupported SRID " + srid + " on " + table);

        return new TableSchema(dataset, table, catalog.key(), srid, List.copyOf(columns));
    }
}
