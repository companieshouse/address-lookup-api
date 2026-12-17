package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadDatabase.Unit;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadDatabase.UnitFailedException;

/**
 * Checks the transaction boundary of {@link JdbcFullLoadDatabase#run} against a real database, using
 * small stand-in procedures in {@code os_ingest}: the real ones are covered by the migration tests.
 */
@Testcontainers(disabledWithoutDocker = true)
class JdbcFullLoadDatabaseIT {

    @Container
    @SuppressWarnings("resource") private static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgis/postgis:18-3.6").asCompatibleSubstituteFor("postgres"))
                    .withCreateContainerCmdModifier(command -> command.withPlatform("linux/amd64"));

    private static final String LOCK_QUERY = "SELECT pg_try_advisory_xact_lock(4242)";
    private static final String COUNT_QUERY = "SELECT count(*) FROM os_ingest.unit_writes";
    private static final String DEFAULT_TIMEOUT = "0";

    private Connection unitConnection;
    private Connection other;

    @BeforeEach
    void createProcedures() throws SQLException {
        unitConnection = connect();
        other = connect();
        try (Statement statement = other.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS os_ingest CASCADE");
            statement.execute("CREATE SCHEMA os_ingest");
            statement.execute("CREATE TABLE os_ingest.unit_writes (note text)");
            statement.execute("""
                    CREATE PROCEDURE os_ingest.write_note(p_note text) LANGUAGE plpgsql AS $$
                    BEGIN
                        INSERT INTO os_ingest.unit_writes VALUES (p_note);
                    END $$""");
            statement.execute("""
                    CREATE PROCEDURE os_ingest.write_lock_and_stall(p_note text) LANGUAGE plpgsql AS $$
                    BEGIN
                        INSERT INTO os_ingest.unit_writes VALUES (p_note);
                        PERFORM pg_advisory_xact_lock(4242);
                        PERFORM pg_sleep(30);
                    END $$""");
        }
    }

    @AfterEach
    void closeConnections() throws SQLException {
        unitConnection.close();
        other.close();
    }

    @Test
    void successfulUnitIsCommittedAndAutoCommitIsRestored() throws SQLException {
        standIns(unitConnection)
                .run(new Unit("write_note", List.of("committed")), Duration.ofSeconds(30));

        assertEquals(1, scalar(other, COUNT_QUERY));
        assertTrue(unitConnection.getAutoCommit());
        assertEquals(DEFAULT_TIMEOUT, show(unitConnection));
    }

    @Test
    void unitThatTimesOutIsCancelledRolledBackAndReleasesItsLock() throws SQLException {
        var database = standIns(unitConnection);
        var stalledUnit = new Unit("write_lock_and_stall", List.of("lost"));
        var shortTimeout = Duration.ofMillis(500);

        var failure = assertThrows(UnitFailedException.class, () -> database.run(stalledUnit, shortTimeout));

        assertEquals("57014", failure.sqlState());
        assertEquals(0, scalar(other, COUNT_QUERY));
        assertTrue(lockIsFree(other));
        assertTrue(unitConnection.getAutoCommit());
        // set_config(..., true) is transaction-local, so the next unit on this connection starts clean.
        assertEquals(DEFAULT_TIMEOUT, show(unitConnection));
    }

    @Test
    void latestFullFindsAPartLoadedFullAndTheLaterOfTwo() throws SQLException {
        try (Statement statement = other.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS os_stage CASCADE");
            statement.execute("CREATE SCHEMA os_stage");
            statement.execute("""
                    CREATE TABLE os_stage.data_package_manifest (
                        release_id text, mode text, target text, package_id text, version_id text,
                        created_at timestamptz DEFAULT now())""");
            assertEquals(Optional.empty(), new JdbcFullLoadDatabase(unitConnection).latestFull());

            statement.execute("INSERT INTO os_stage.data_package_manifest VALUES"
                    + " ('rel-1', 'FULL', '2026-05-01', '26094', '1'),"
                    + " ('rel-2', 'FULL', '2026-06-01', '26094', '2'),"
                    + " ('rel-3', 'COU', '2026-07-01', '26095', '3')");
        }

        assertEquals(
                Optional.of(new FullLoadRelease("rel-2", "26094", "2", "2026-06-01")),
                new JdbcFullLoadDatabase(unitConnection).latestFull());
    }

    private static JdbcFullLoadDatabase standIns(Connection connection) {
        return new JdbcFullLoadDatabase(
                connection,
                Map.of(
                        "write_note", "CALL os_ingest.write_note(?)",
                        "write_lock_and_stall", "CALL os_ingest.write_lock_and_stall(?)"));
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static boolean lockIsFree(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
                var rs = statement.executeQuery(LOCK_QUERY)) {
            rs.next();
            return rs.getBoolean(1);
        }
    }

    private static long scalar(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
                var rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String show(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
                var rs = statement.executeQuery("SHOW statement_timeout")) {
            rs.next();
            return rs.getString(1);
        }
    }
}
