package uk.gov.companieshouse.addresslookup.dboperation.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import uk.gov.companieshouse.addresslookup.dboperation.connection.ConnectionFactory;
import uk.gov.companieshouse.addresslookup.dboperation.credentials.DatabaseCredentials;
import uk.gov.companieshouse.addresslookup.dboperation.flyway.Command;
import uk.gov.companieshouse.addresslookup.dboperation.flyway.FlywayRunner;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.JdbcFullLoadDatabase;
import uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException;

/**
 * Runs the real {@code database/migrations} (zipped as the gather-snapshot job zips them) and small
 * fixtures against PostGIS, through the same service the Lambda handler uses.
 */
@Testcontainers(disabledWithoutDocker = true)
class MigrationServiceIT {

    @Container
    @SuppressWarnings("resource") private static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgis/postgis:18-3.6")
                            .asCompatibleSubstituteFor("postgres"))
                    .withCreateContainerCmdModifier(command -> command.withPlatform("linux/amd64"));

    private static final AtomicInteger DATABASES = new AtomicInteger();
    private static final String KEY =
            "address-lookup/db-schema-snapshots/address-lookup-db-test.zip";
    private static final List<String> BASELINE =
            List.of(
                    "V2026.001__create_postgis_and_schemas.sql",
                    "V2026.002__create_dataset_contract.sql",
                    "V2026.003__create_active_tables_and_release_history.sql",
                    "V2026.004__create_staging_manifest_and_import_ledger.sql",
                    "V2026.005__create_release_functions_and_active_indexes.sql",
                    "V2026.006__create_upload_lambda_role.sql",
                    "V2026.007__create_address_lookup_view.sql",
                    "V2026.008__create_full_load_procedures.sql",
                    "V2026.009__expose_royalmail_filter_columns.sql",
                    "V2026.010__create_full_load_unit_procedures.sql",
                    "V2026.011__grant_upload_cou_apply.sql");

    private String database;

    @BeforeEach
    void freshDatabase() throws SQLException {
        database = "migrate_" + DATABASES.incrementAndGet();
        try (Connection admin = connect(POSTGRES.getDatabaseName());
                var statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }
    }

    // ---- The real address lookup migrations ------------------------------------------------

    @Test
    void infoListsTheBaselineOnAnEmptyDatabase() throws Exception {
        var result = run(realMigrations(), Command.INFO);

        assertEquals(BASELINE, result.get("pending"));
        assertNull(result.get("schemaVersion"));
        assertFalse(schemaExists("os_data"), "info must not change anything");
    }

    @Test
    void migrateAppliesTheBaselineThenIsANoOp() throws Exception {
        byte[] snapshot = realMigrations();

        var first = run(snapshot, Command.MIGRATE);
        assertEquals("SUCCESS", first.get("status"));
        assertEquals(BASELINE, first.get("applied"));
        assertEquals("2026.011", first.get("schemaVersion"));
        assertTrue(viewExists("address_lookup", "address_lookup"));
        assertEquals(
                0,
                count("SELECT count(*) FROM address_lookup.address_lookup"),
                "no seed data ships");
        assertEquals(12, count("SELECT count(*) FROM os_control.index_definition"));

        assertEquals(List.of(), run(snapshot, Command.MIGRATE).get("applied"));
        var validate = run(snapshot, Command.VALIDATE);
        assertEquals(true, validate.get("valid"));
        assertEquals(List.of(), validate.get("pending"));
        assertEquals("2026.011", validate.get("schemaVersion"));
    }

    @Test
    void importedDatasetsSkipsLedgerRowsThatDisagreeWithTheManifest() throws Exception {
        run(realMigrations(), Command.MIGRATE);
        try (Connection connection = connect(database);
                var statement = connection.createStatement()) {
            statement.execute("""
                    INSERT INTO os_stage.data_package_manifest
                        (release_id, mode, target, package_id, version_id, datasets)
                    VALUES ('rel-1', 'FULL', '2026-05-01', 'p1', 'v1',
                        '[{"dataset": "add_gb_royalmailaddress",
                           "file": "add_gb_royalmailaddress.csv", "rows": 10},
                          {"dataset": "add_isl_royalmailaddress",
                           "file": "add_isl_royalmailaddress.csv", "rows": 20}]')""");
            // One ledger row agrees with the manifest, one holds a different row count and one
            // dataset has no row at all; only the agreeing one may count as imported.
            statement.execute("INSERT INTO os_stage.import_ledger (release_id, dataset, file, rows)"
                    + " VALUES ('rel-1', 'add_gb_royalmailaddress',"
                    + " 'add_gb_royalmailaddress.csv', 10)");
            statement.execute("INSERT INTO os_stage.import_ledger (release_id, dataset, file, rows)"
                    + " VALUES ('rel-1', 'add_isl_royalmailaddress',"
                    + " 'add_isl_royalmailaddress.csv', 19)");

            var fullLoad = new JdbcFullLoadDatabase(connection);
            assertEquals(
                    Set.of("add_gb_royalmailaddress"),
                    fullLoad.importedDatasets("rel-1"));

            // The mismatched dataset explains itself; a matching or absent one has no problem.
            assertEquals(
                    Optional.of("add_isl_royalmailaddress: ROW_COUNT_MISMATCH (expected 20, loaded 19)"),
                    fullLoad.importProblem("rel-1", "add_isl_royalmailaddress"));
            assertTrue(fullLoad.importProblem("rel-1", "add_gb_royalmailaddress").isEmpty());
            assertTrue(fullLoad.importProblem("rel-1", "add_gb_builtaddress").isEmpty());
        }
    }

    @Test
    void resultIdentifiesTheExactSnapshot() throws Exception {
        byte[] snapshot = realMigrations();
        var result = run(snapshot, Command.INFO);

        assertEquals("info", result.get("command"));
        assertTrue((Long) result.get("durationMs") >= 0);
        @SuppressWarnings("unchecked")
        var described = (Map<String, Object>) result.get("snapshot");
        assertEquals("snapshot-bucket", described.get("bucket"));
        assertEquals(KEY, described.get("key"));
        assertEquals("v1", described.get("versionId"));
        assertEquals(sha256(snapshot), described.get("sha256"));
        assertEquals((long) snapshot.length, described.get("bytes"));
        assertEquals(BASELINE.size(), described.get("files"));
    }

    // ---- Fixtures: edits, naming, atomicity, locks, errors ---------------------------------

    @Test
    void editedMigrationFailsValidationAndNothingMoreIsApplied() throws Exception {
        run(
                fixture(Map.of("V1__first.sql", "CREATE TABLE first_table (id int);")),
                Command.MIGRATE);

        byte[] tampered =
                fixture(
                        Map.of(
                                "V1__first.sql", "CREATE TABLE first_table (id bigint);",
                                "V2__second.sql", "CREATE TABLE second_table (id int);"));
        var e = assertThrows(MigrationException.class, () -> run(tampered, Command.MIGRATE));

        assertEquals(MigrationException.Code.VALIDATION_FAILED, e.code());
        assertFalse(tableExists("public", "second_table"));
        assertEquals(
                MigrationException.Code.VALIDATION_FAILED,
                assertThrows(MigrationException.class, () -> run(tampered, Command.VALIDATE))
                        .code());
    }

    @Test
    void misnamedMigrationFailsInsteadOfBeingSkipped() throws Exception {
        byte[] snapshot =
                fixture(
                        Map.of(
                                "V1__first.sql",
                                "CREATE TABLE first_table (id int);",
                                "V2_missing_separator.sql",
                                "SELECT 1;"));

        var e = assertThrows(MigrationException.class, () -> run(snapshot, Command.MIGRATE));

        assertEquals(MigrationException.Code.VALIDATION_FAILED, e.code());
        assertFalse(tableExists("public", "first_table"));
    }

    @Test
    void failingMigrationRollsBackCompletely() throws Exception {
        byte[] snapshot =
                fixture(
                        Map.of(
                                "V1__half.sql",
                                "CREATE TABLE half_table (id int);\n"
                                        + "SELECT * FROM does_not_exist;"));

        var e = assertThrows(MigrationException.class, () -> run(snapshot, Command.MIGRATE));

        assertEquals(MigrationException.Code.MIGRATION_FAILED, e.code());
        assertFalse(tableExists("public", "half_table"), "the first statement must be rolled back");
    }

    @Test
    void concurrentIndexMigrationRunsOnItsOwn() throws Exception {
        byte[] snapshot =
                fixture(
                        Map.of(
                                "V1__table.sql",
                                "CREATE TABLE indexed_table (id int, postcode text);",
                                "V2__index.sql",
                                "CREATE INDEX CONCURRENTLY IF NOT EXISTS"
                                        + " indexed_table_postcode_idx ON public.indexed_table"
                                        + " (postcode);"));

        var result = run(snapshot, Command.MIGRATE);

        assertEquals(List.of("V1__table.sql", "V2__index.sql"), result.get("applied"));
        assertEquals(
                1,
                count(
                        "SELECT count(*) FROM pg_indexes WHERE indexname ="
                                + " 'indexed_table_postcode_idx'"));
    }

    @Test
    void migrationGivesUpWhenALockIsHeldPastTheTimeout() throws Exception {
        run(fixture(Map.of("V1__table.sql", "CREATE TABLE busy_table (id int);")), Command.MIGRATE);
        byte[] next =
                fixture(
                        Map.of(
                                "V1__table.sql", "CREATE TABLE busy_table (id int);",
                                "V2__alter.sql",
                                "ALTER TABLE public.busy_table ADD COLUMN extra int;"));

        try (Connection reader = connect(database)) {
            reader.setAutoCommit(false);
            reader.createStatement().execute("LOCK TABLE public.busy_table IN ACCESS SHARE MODE");
            long started = System.nanoTime();
            var e =
                    assertThrows(
                            MigrationException.class,
                            () -> run(next, Command.MIGRATE, "1s", false));
            long millis = (System.nanoTime() - started) / 1_000_000;

            assertEquals(MigrationException.Code.MIGRATION_FAILED, e.code());
            assertTrue(e.getMessage().contains("lock timeout"), e.getMessage());
            assertTrue(millis < 10_000, "gave up after " + millis + " ms");
            reader.rollback();
        }
        assertEquals(
                List.of("V2__alter.sql"),
                run(next, Command.MIGRATE).get("applied"),
                "a re-run succeeds");
    }

    @Test
    void twoConcurrentMigrationsApplyABlockedMigrationExactlyOnce() throws Exception {
        run(
                fixture(Map.of("V1__table.sql", "CREATE TABLE shared_table (id int);")),
                Command.MIGRATE);
        byte[] next =
                fixture(
                        Map.of(
                                "V1__table.sql", "CREATE TABLE shared_table (id int);",
                                "V2__alter.sql",
                                "ALTER TABLE public.shared_table ADD COLUMN extra int;"));

        try (Connection reader = connect(database);
                var readerStatement = reader.createStatement();
                ExecutorService runners = Executors.newFixedThreadPool(2)) {
            reader.setAutoCommit(false);
            readerStatement.execute("LOCK TABLE public.shared_table IN ACCESS SHARE MODE");

            Future<Map<String, Object>> firstRun = runners.submit(() -> run(next, Command.MIGRATE));
            awaitCountAbove(
                    "SELECT count(*) FROM pg_locks l JOIN pg_database d ON d.oid = l.database WHERE"
                            + " d.datname = current_database() AND l.locktype = 'relation' AND NOT"
                            + " l.granted",
                    0);

            String advisoryLockAttempts =
                    "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND"
                            + " pid <> pg_backend_pid() AND query LIKE '%pg_try_advisory_lock%'";
            int advisoryLockAttemptsBeforeSecondRun = count(advisoryLockAttempts);
            Future<Map<String, Object>> secondRun =
                    runners.submit(() -> run(next, Command.MIGRATE));
            awaitCountAbove(advisoryLockAttempts, advisoryLockAttemptsBeforeSecondRun);

            reader.rollback();
            var firstResult = firstRun.get(60, TimeUnit.SECONDS);
            var secondResult = secondRun.get(60, TimeUnit.SECONDS);

            assertEquals("SUCCESS", firstResult.get("status"));
            assertEquals("SUCCESS", secondResult.get("status"));
            assertEquals(List.of("V2__alter.sql"), firstResult.get("applied"));
            assertEquals(
                    List.of(),
                    secondResult.get("applied"),
                    "the second run waits and finds nothing pending");
        }
        assertEquals(
                1,
                count(
                        "SELECT count(*) FROM flyway_schema_history WHERE version = '2' AND"
                                + " success"));
    }

    @Test
    void repairRunsOnlyWhenAllowed() throws Exception {
        byte[] snapshot = fixture(Map.of("V1__first.sql", "CREATE TABLE first_table (id int);"));
        run(snapshot, Command.MIGRATE);

        assertEquals(
                MigrationException.Code.REPAIR_DISABLED,
                assertThrows(MigrationException.class, () -> run(snapshot, Command.REPAIR)).code());
        var repaired = run(snapshot, Command.REPAIR, "10s", true);
        assertEquals("SUCCESS", repaired.get("status"));
        assertEquals("1", repaired.get("schemaVersion"));
        assertEquals(List.of(), repaired.get("repaired"));
    }

    @Test
    void repairReportsTheMigrationsItAlignedByFileName() throws Exception {
        run(
                fixture(Map.of("V1__first.sql", "CREATE TABLE first_table (id int);")),
                Command.MIGRATE);
        byte[] edited =
                fixture(Map.of("V1__first.sql", "CREATE TABLE first_table (id int); -- edited"));

        var repaired = run(edited, Command.REPAIR, "10s", true);

        assertEquals(List.of("V1__first.sql"), repaired.get("repaired"));
        assertFalse(
                ((List<?>) repaired.get("repairActions")).isEmpty(),
                "Flyway describes what it repaired");
        assertEquals(
                true,
                run(edited, Command.VALIDATE).get("valid"),
                "the checksum is aligned after repair");
    }

    @Test
    void repairOfTwoMigrationsListsBothFileNames() throws Exception {
        run(
                fixture(
                        Map.of(
                                "V1__first.sql", "CREATE TABLE first_table (id int);",
                                "V2__second.sql", "CREATE TABLE second_table (id int);")),
                Command.MIGRATE);
        byte[] edited =
                fixture(
                        Map.of(
                                "V1__first.sql", "CREATE TABLE first_table (id int); -- edited",
                                "V2__second.sql", "CREATE TABLE second_table (id int); -- edited"));

        var repaired = run(edited, Command.REPAIR, "10s", true);

        assertEquals(
                Set.of("V1__first.sql", "V2__second.sql"),
                Set.copyOf((List<?>) repaired.get("repaired")));
        assertEquals(
                1,
                ((List<?>) repaired.get("repairActions")).size(),
                "one action summarises both files");
    }

    @Test
    void validateReportsPendingMigrationsWithoutFailing() throws Exception {
        run(
                fixture(Map.of("V1__first.sql", "CREATE TABLE first_table (id int);")),
                Command.MIGRATE);
        byte[] withPending =
                fixture(
                        Map.of(
                                "V1__first.sql", "CREATE TABLE first_table (id int);",
                                "V2__second.sql", "CREATE TABLE second_table (id int);"));

        var validate = run(withPending, Command.VALIDATE);

        assertEquals(true, validate.get("valid"));
        assertEquals(List.of("V2__second.sql"), validate.get("pending"));
        assertEquals("1", validate.get("schemaVersion"));
        assertFalse(tableExists("public", "second_table"), "validate must not apply anything");
    }

    @Test
    void checksumMismatchIsReportedBeforeTheDatabaseIsTouched() throws Exception {
        byte[] snapshot = realMigrations();
        var request = new MigrationRequest(Command.MIGRATE, KEY, "v1", "0".repeat(64));

        var migrationService = service(snapshot, "10s", false);

        var e = assertThrows(MigrationException.class, () -> migrationService.handle(request));

        assertEquals(MigrationException.Code.BUNDLE_CHECKSUM_MISMATCH, e.code());
        assertFalse(schemaExists("os_data"));
    }

    @Test
    void unreachableDatabaseIsReported() throws Exception {
        byte[] snapshot = realMigrations();
        var service =
                new MigrationService(
                        config("10s", false),
                        (_, _, _) -> new ByteArrayInputStream(snapshot),
                        _ -> new DatabaseCredentials(
                                "jdbc:postgresql://127.0.0.1:1/none", "u", "p"),
                        ConnectionFactory.jdbc(),
                        new FlywayRunner());

        var request = new MigrationRequest(Command.INFO, KEY, "v1", sha256(snapshot));

        var e = assertThrows(MigrationException.class, () -> service.handle(request));

        assertEquals(MigrationException.Code.DATABASE_UNAVAILABLE, e.code());
    }

    // ---- Helpers ---------------------------------------------------------------------------

    private Map<String, Object> run(byte[] snapshot, Command command) throws Exception {
        return run(snapshot, command, "10s", false);
    }

    private Map<String, Object> run(
            byte[] snapshot, Command command, String lockTimeout, boolean allowRepair)
            throws Exception {
        return service(snapshot, lockTimeout, allowRepair)
                .handle(new MigrationRequest(command, KEY, "v1", sha256(snapshot)))
                .toMap();
    }

    private MigrationService service(byte[] snapshot, String lockTimeout, boolean allowRepair) {
        return new MigrationService(
                config(lockTimeout, allowRepair),
                (bucket, key, _) -> {
                    assertEquals("snapshot-bucket", bucket);
                    assertEquals(KEY, key);
                    return new ByteArrayInputStream(snapshot);
                },
                name -> {
                    assertEquals("/address-lookup/test/db/schema-owner", name);
                    return new DatabaseCredentials(
                            jdbcUrl(database), POSTGRES.getUsername(), POSTGRES.getPassword());
                },
                ConnectionFactory.jdbc(),
                new FlywayRunner());
    }

    private static MigrationConfig config(String lockTimeout, boolean allowRepair) {
        return new MigrationConfig(
                "snapshot-bucket",
                "/address-lookup/test/db/schema-owner",
                allowRepair,
                lockTimeout,
                50_000_000,
                1000);
    }

    /**
     * Mirrors the gather-snapshot job: database/migrations/*.sql stored as migrations/<file>.
     * Placeholders such as {@code .gitkeep} are left out, because a snapshot holds only migrations.
     */
    private static byte[] realMigrations() throws IOException {
        Path migrations =
                Path.of(System.getProperty("database.dir", "../../database")).resolve("migrations");
        var files = new TreeMap<String, String>();
        try (var paths = Files.list(migrations)) {
            for (Path file : paths.filter(path -> path.getFileName().toString().endsWith(".sql")).toList())
                files.put(file.getFileName().toString(), Files.readString(file));
        }
        return fixture(files);
    }

    private static byte[] fixture(Map<String, String> migrations) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (var e : new TreeMap<>(migrations).entrySet()) {
                zip.putNextEntry(new ZipEntry("migrations/" + e.getKey()));
                zip.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static String jdbcUrl(String db) {
        return "jdbc:postgresql://%s:%d/%s"
                .formatted(POSTGRES.getHost(), POSTGRES.getMappedPort(5432), db);
    }

    private static Connection connect(String db) throws SQLException {
        return DriverManager.getConnection(
                jdbcUrl(db), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private boolean exists(String sql, String... args) throws SQLException {
        try (var c = connect(database);
                var s = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++)
                s.setString(i + 1, args[i]);
            try (var rows = s.executeQuery()) {
                return rows.next();
            }
        }
    }

    private int count(String sql) throws SQLException {
        try (var c = connect(database);
                var s = c.createStatement();
                var rows = s.executeQuery(sql)) {
            rows.next();
            return rows.getInt(1);
        }
    }

    /** Polls the count query every 50 ms for up to 30 seconds until it is above the baseline. */
    private void awaitCountAbove(String countSql, int baseline) throws SQLException {
        try (var probe = connect(database);
                var statement = probe.createStatement()) {
            for (int attempt = 0; attempt < 600; attempt++) {
                try (var rows = statement.executeQuery(countSql)) {
                    rows.next();
                    if (rows.getInt(1) > baseline)
                        return;
                }
                statement.execute("SELECT pg_sleep(0.05)");
            }
        }
        fail("Timed out waiting for: " + countSql);
    }

    private boolean schemaExists(String schema) throws SQLException {
        return exists("SELECT 1 FROM information_schema.schemata WHERE schema_name = ?", schema);
    }

    private boolean tableExists(String schema, String table) throws SQLException {
        return exists(
                "SELECT 1 FROM information_schema.tables WHERE table_schema = ? AND table_name = ?"
                        + " AND table_type = 'BASE TABLE'",
                schema,
                table);
    }

    private boolean viewExists(String schema, String view) throws SQLException {
        return exists(
                "SELECT 1 FROM information_schema.views WHERE table_schema = ? AND table_name = ?",
                schema,
                view);
    }
}
