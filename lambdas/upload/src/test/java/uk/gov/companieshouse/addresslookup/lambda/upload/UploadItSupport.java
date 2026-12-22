package uk.gov.companieshouse.addresslookup.lambda.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport;
import uk.gov.companieshouse.addresslookup.lambda.upload.apply.TableSchema;
import uk.gov.companieshouse.logging.StructuredLogger;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.DatasetCatalog;

/**
 * Shared PostGIS fixture for the Upload integration tests: one container per test JVM, migrated once
 * from the real Flyway scripts, with the {@code als_upload} login, the FULL-load helpers and
 * structured-log capture.
 */
final class UploadItSupport {
    private static final Logger STRUCTURED_LOGGER =
            (Logger) LoggerFactory.getLogger(StructuredLogger.class);

    static final String PACKAGE_ID = "26088";
    static final String UPLOAD_USER = "als_upload";
    static final String UPLOAD_PASSWORD = "upload_test_pw";
    static final String FULL_ID = "00000000-0000-0000-0000-0000000000f0";
    static final LocalDate FULL_TARGET = LocalDate.of(2026, 11, 30);

    private static final PostgreSQLContainer POSTGRES = startAndMigrate();

    /** Real column types per dataset, read once from the migrated database. */
    private static final Map<String, List<TableSchema.Column>> COLUMNS = new HashMap<>();

    private UploadItSupport() {}

    // Stopped by the Testcontainers reaper when the test JVM exits.
    @SuppressWarnings("resource")
    private static PostgreSQLContainer startAndMigrate() {
        var container =
                new PostgreSQLContainer(
                        DockerImageName.parse("postgis/postgis:18-3.6")
                                .asCompatibleSubstituteFor("postgres"))
                        .withCreateContainerCmdModifier(command -> command.withPlatform("linux/amd64"))
                        // SSL on (image's self-signed cert) so UploadServiceIT can pass sslmode=require.
                        .withCommand(
                                "postgres", "-c", "fsync=off", "-c", "ssl=on",
                                "-c", "ssl_cert_file=/etc/ssl/certs/ssl-cert-snakeoil.pem",
                                "-c", "ssl_key_file=/etc/ssl/private/ssl-cert-snakeoil.key");
        container.start();
        try (Connection connection =
                DriverManager.getConnection(
                        container.getJdbcUrl(), container.getUsername(), container.getPassword());
                Statement statement = connection.createStatement()) {
            // The role must exist before Flyway so the guarded grant migrations apply to it.
            statement.execute("CREATE ROLE " + UPLOAD_USER + " LOGIN PASSWORD '" + UPLOAD_PASSWORD + "'");
            Flyway.configure()
                    .dataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword())
                    .locations("filesystem:" + repositoryRoot().resolve("database/migrations").toAbsolutePath())
                    .load()
                    .migrate();
            statement.execute("CALL os_control.create_active_indexes()");
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot prepare the test database", e);
        }
        return container;
    }

    /** Empties every table a test writes and restores any primary key a previous test dropped. */
    static void resetData() throws SQLException {
        try (Connection connection = admin(); Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE os_data.release_history CASCADE");
            for (Dataset dataset : Dataset.values()) {
                statement.execute(
                        "TRUNCATE os_data." + DatasetCatalog.table(dataset).physical() + " CASCADE");
            }
            statement.execute("CALL os_control.create_active_indexes()");
            statement.execute("TRUNCATE os_stage.data_package_manifest, os_stage.import_ledger");
        }
    }

    static String jdbcUrl() {
        return POSTGRES.getJdbcUrl();
    }

    static void seedFull(List<Long> keys) throws Exception {
        try (Connection connection = admin()) {
            for (Dataset dataset : Dataset.values()) {
                TableSchema schema = TableSchema.load(connection, dataset);
                for (Long key : keys)
                    insertActiveRow(connection, schema, key, FULL_ID);
            }
            var rowCounts = new LinkedHashMap<String, Integer>();
            for (Dataset dataset : Dataset.values())
                rowCounts.put(dataset.datasetName(), keys.size());
            try (PreparedStatement statement =
                    connection.prepareStatement(
                            "INSERT INTO os_data.release_history (release_id, mode, target, row_counts)"
                                    + " VALUES (?, 'FULL', ?, ?::jsonb)")) {
                statement.setString(1, FULL_ID);
                statement.setString(2, FULL_TARGET.toString());
                statement.setString(3, RuntimeSupport.JSON.writeValueAsString(rowCounts));
                statement.executeUpdate();
            }
        }
    }

    /** Inserts one row filling every NOT NULL column, as a FULL load would leave it. */
    static void insertActiveRow(Connection connection, TableSchema schema, long key, String releaseId)
            throws SQLException {
        var columns = new ArrayList<String>();
        var values = new ArrayList<String>();
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "SELECT a.attname, format_type(a.atttypid, a.atttypmod) AS type"
                                + " FROM pg_attribute a"
                                + " WHERE a.attrelid = ?::regclass AND a.attnum > 0"
                                + " AND NOT a.attisdropped AND a.attnotnull"
                                + " ORDER BY a.attnum")) {
            statement.setString(1, schema.table());
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String name = rows.getString("attname");
                    String type = rows.getString("type");
                    columns.add("\"" + name + "\"");
                    values.add(sqlValue(name, type, schema, key, releaseId));
                }
            }
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    "INSERT INTO "
                            + schema.table()
                            + " ("
                            + String.join(",", columns)
                            + ") VALUES ("
                            + String.join(",", values)
                            + ")");
        }
    }

    static String sqlValue(String name, String type, TableSchema schema, long key, String releaseId) {
        if (name.equals(schema.keyColumn()))
            return String.valueOf(key);
        if (name.equals("release_id"))
            return "'" + releaseId + "'";
        if (name.equals("geometry")) {
            boolean british = schema.srid() == 27700;
            return "ST_SetSRID(ST_MakePoint("
                    + (british ? "450000, 300000" : "-1.5, 52.5")
                    + "), "
                    + schema.srid()
                    + ")";
        }
        String normalised = type.toLowerCase(Locale.ROOT);
        if (normalised.startsWith("timestamp") || normalised.startsWith("date"))
            return "'" + FULL_TARGET + "'";
        if (normalised.startsWith("boolean"))
            return "false";
        if (normalised.contains("int") || normalised.contains("numeric"))
            return "1";
        return "'x'";
    }

    /** One CSV row with sensible values for every catalog column, overridden as given. */
    static String row(Dataset dataset, long key, String changetype) {
        return row(dataset, key, changetype, Map.of());
    }

    static String row(Dataset dataset, long key, String changetype, Map<String, String> overrides) {
        var cells = new LinkedHashMap<String, String>();
        for (var column : columnsOf(dataset)) {
            String type = column.type();
            String value;
            if (column.name().equals(DatasetCatalog.table(dataset).key()))
                value = String.valueOf(key);
            else if (column.name().equals("versionavailablefromdate"))
                value = FULL_TARGET + " 00:00:00";
            else if (column.name().equals("versionavailabletodate"))
                value = "";
            else if (column.name().equals("changetype"))
                value = changetype;
            else if (type.contains("int") || type.contains("numeric"))
                value = "1";
            else if (type.startsWith("timestamp"))
                value = FULL_TARGET + " 00:00:00";
            else if (type.startsWith("date"))
                value = FULL_TARGET.toString();
            else if (type.startsWith("bool"))
                value = "false";
            else
                value = "x";
            cells.put(column.name(), value);
        }
        cells.putAll(overrides);
        var header = DatasetCatalog.table(dataset).header();
        var values = new ArrayList<String>();
        for (String name : header.split(","))
            values.add(cells.getOrDefault(name, ""));
        return header + "\n" + String.join(",", values) + "\n";
    }

    static String csv(String... rows) {
        return String.join("", rows);
    }

    static synchronized List<TableSchema.Column> columnsOf(Dataset dataset) {
        return COLUMNS.computeIfAbsent(dataset.datasetName(), name -> loadColumns(dataset));
    }

    static List<TableSchema.Column> loadColumns(Dataset dataset) {
        try (Connection connection = admin()) {
            return TableSchema.load(connection, dataset).columns();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    static String schemaVersion(Dataset dataset) {
        return DatasetCatalog.table(dataset).version();
    }

    static ByteArrayInputStream stream(String content) {
        return new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
    }

    static Connection admin() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    static Connection uploadUser() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), UPLOAD_USER, UPLOAD_PASSWORD);
    }

    static long count(Connection connection, String table) throws SQLException {
        return count(connection, table, "true");
    }

    static long count(Connection connection, String table, String where) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT count(*) FROM " + table + " WHERE " + where)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    static void assertRow(Connection connection, String table, String where, String expectation)
            throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rows =
                        statement.executeQuery(
                                "SELECT count(*) FROM " + table + " WHERE " + where + " AND " + expectation)) {
            rows.next();
            assertEquals(1, rows.getLong(1), "expected one row in " + table + " where " + where + " and " + expectation);
        }
    }

    static Path repositoryRoot() {
        Path candidate = Path.of("").toAbsolutePath();
        while (candidate != null && !Files.isDirectory(candidate.resolve("database/migrations"))) {
            candidate = candidate.getParent();
        }
        assertNotNull(candidate, "Could not locate database/migrations from the test directory");
        return candidate;
    }

    static ListAppender<ILoggingEvent> captureStructuredLogs() {
        var appender = new ListAppender<ILoggingEvent>();
        appender.setContext((LoggerContext) LoggerFactory.getILoggerFactory());
        appender.start();
        // The shared test-jar's logback-test.xml sets root to ERROR, which would drop these INFO events.
        STRUCTURED_LOGGER.setLevel(Level.INFO);
        STRUCTURED_LOGGER.addAppender(appender);
        return appender;
    }

    static void stopCapturingStructuredLogs(ListAppender<ILoggingEvent> appender) {
        STRUCTURED_LOGGER.detachAppender(appender);
        STRUCTURED_LOGGER.setLevel(null);
        appender.stop();
    }

    static String structuredField(ILoggingEvent event, String field) {
        for (Object argument : event.getArgumentArray()) {
            if (argument instanceof Map<?, ?> logData
                    && logData.get("data") instanceof Map<?, ?> data
                    && data.get(field) != null) {
                return data.get(field).toString();
            }
        }
        return null;
    }
}
