package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadDatabase.Unit;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadDatabase.UnitFailedException;
import uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException;

/** The SQL against a real database is covered by {@code JdbcFullLoadDatabaseIT}; this checks the JDBC handling. */
class JdbcFullLoadDatabaseTest {

    private static final String SET_TIMEOUT = "SELECT set_config('statement_timeout', ?, true)";
    private static final String CALL = "CALL os_ingest.full_import_dataset(?,?,?,?,?)";
    private static final Duration UNIT_TIMEOUT = Duration.ofSeconds(30);
    private static final Unit UNIT =
            new Unit("full_import_dataset", List.of("rel-1", "add_gb_builtaddress", "bucket", "eu-west-2", "csv-key"));

    private final Connection connection = mock(Connection.class);
    private final PreparedStatement query = mock(PreparedStatement.class);
    private final PreparedStatement timeout = mock(PreparedStatement.class);
    private final PreparedStatement call = mock(PreparedStatement.class);
    private final JdbcFullLoadDatabase database = new JdbcFullLoadDatabase(connection);

    @BeforeEach
    void connect() throws SQLException {
        when(connection.prepareStatement(anyString())).thenReturn(query);
        when(connection.prepareStatement(SET_TIMEOUT)).thenReturn(timeout);
        when(connection.prepareStatement(CALL)).thenReturn(call);
    }

    private void givenRows(String... values) throws SQLException {
        ResultSet rows = mock(ResultSet.class);
        var position = new AtomicInteger();
        when(rows.next()).thenAnswer(_ -> position.getAndIncrement() < values.length);
        when(rows.getString(1)).thenAnswer(_ -> values[position.get() - 1]);
        when(query.executeQuery()).thenReturn(rows);
    }

    private void givenReleaseRow(String releaseId, String dataPackage, String versionId, String target)
            throws SQLException {
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString(1)).thenReturn(releaseId);
        when(rows.getString(2)).thenReturn(dataPackage);
        when(rows.getString(3)).thenReturn(versionId);
        when(rows.getString(4)).thenReturn(target);
        when(query.executeQuery()).thenReturn(rows);
    }

    @Test
    void releaseReadsTheManifestRowAndBindsThePackageAndVersion() throws SQLException {
        givenReleaseRow("rel-2", "26094", "158437", "2026-12-01");

        assertEquals(
                Optional.of(new FullLoadRelease("rel-2", "26094", "158437", "2026-12-01")),
                database.release("26094", "158437"));

        verify(query).setString(1, "26094");
        verify(query).setString(2, "158437");
    }

    @Test
    void releaseIsEmptyWhenNothingWasPrepared() throws SQLException {
        givenRows();

        assertEquals(Optional.empty(), database.release("26094", "158437"));
    }

    @Test
    void latestFullReportsTheFullManifestRowWithItsIdsAndTarget() throws SQLException {
        givenReleaseRow("rel-1", "26094", "158437", "2026-12-01");

        assertEquals(
                Optional.of(new FullLoadRelease("rel-1", "26094", "158437", "2026-12-01")),
                database.latestFull());
    }

    @Test
    void latestFullIsEmptyUntilAFullIsPrepared() throws SQLException {
        givenRows();

        assertEquals(Optional.empty(), database.latestFull());
    }

    @Test
    void listQueriesReturnTheFirstColumnInOrder() throws SQLException {
        givenRows("a", "b");
        assertEquals(List.of("a", "b"), database.datasets());

        givenRows("a_pkey", "a_idx");
        assertEquals(List.of("a_pkey", "a_idx"), database.indexNames());

        givenRows("add_gb_builtaddress");
        assertEquals(Set.of("add_gb_builtaddress"), database.importedDatasets("rel-1"));
        verify(query).setString(1, "rel-1");

        givenRows("a_pkey", "b_pkey");
        assertEquals(Set.of("a_pkey", "b_pkey"), database.existingIndexNames());
    }

    @Test
    void releaseCompleteAndRecordedAreTrueOnlyWhenARowComesBack() throws SQLException {
        givenRows("y");
        assertTrue(database.releaseComplete("rel-1"));
        givenRows("rel-1");
        assertTrue(database.releaseRecorded("rel-1"));

        givenRows();
        assertFalse(database.releaseComplete("rel-1"));
        givenRows();
        assertFalse(database.releaseRecorded("rel-1"));
    }

    @Test
    void readFailureIsReportedAsDatabaseUnavailableWithTheSqlStateAndDriverMessage() throws SQLException {
        var driverFailure = new SQLException("connection reset", "08006");
        when(query.executeQuery()).thenThrow(driverFailure);

        var failure = assertThrows(MigrationException.class, database::datasets);

        assertEquals(MigrationException.Code.DATABASE_UNAVAILABLE, failure.code());
        assertTrue(failure.getMessage().contains("08006"));
        assertTrue(failure.getMessage().contains("connection reset"));
        assertSame(driverFailure, failure.getCause());
    }

    @Test
    void aStatementThatCannotBindItsParametersIsClosedAndReportedAsDatabaseUnavailable() throws SQLException {
        doThrow(new SQLException("bad parameter type", "07002")).when(query).setString(1, "rel-1");

        var failure = assertThrows(MigrationException.class, () -> database.importedDatasets("rel-1"));

        assertEquals(MigrationException.Code.DATABASE_UNAVAILABLE, failure.code());
        verify(query).close();
    }

    @Test
    void successfulUnitSetsTheTimeoutCallsTheProcedureCommitsAndRestoresAutoCommit() throws SQLException {
        database.run(UNIT, Duration.ofSeconds(90));

        var order = inOrder(connection, timeout, call);
        order.verify(connection).setAutoCommit(false);
        order.verify(timeout).setString(1, "90000ms");
        order.verify(call).setString(1, "rel-1");
        order.verify(call).setString(2, "add_gb_builtaddress");
        order.verify(call).setString(3, "bucket");
        order.verify(call).setString(4, "eu-west-2");
        order.verify(call).setString(5, "csv-key");
        order.verify(call).execute();
        order.verify(connection).commit();
        order.verify(connection).setAutoCommit(true);
    }

    @Test
    void unitOutsideTheAllowListIsRejectedBeforeAnySqlRuns() throws SQLException {
        var unknown = new Unit("full_import_dataset; DROP SCHEMA os_data", List.of());

        assertThrows(IllegalArgumentException.class, () -> database.run(unknown, UNIT_TIMEOUT));

        verify(connection, never()).setAutoCommit(false);
        verify(connection, never()).prepareStatement(anyString());
    }

    @Test
    void timeoutIsNeverBelowOneMillisecond() throws SQLException {
        database.run(UNIT, Duration.ZERO);

        verify(timeout).setString(1, "1ms");
    }

    @Test
    void failedUnitIsRolledBackAndReportsItsSqlState() throws SQLException {
        doThrow(new SQLException("canceling statement", "57014")).when(call).execute();

        var failure = assertThrows(UnitFailedException.class, () -> database.run(UNIT, UNIT_TIMEOUT));

        assertEquals("57014", failure.sqlState());
        verify(connection).rollback();
        verify(connection, never()).commit();
        verify(connection).setAutoCommit(true);
    }

    @Test
    void failedAutoCommitRestoreDoesNotHideTheUnitFailure() throws SQLException {
        doThrow(new SQLException("boom", "23505")).when(call).execute();
        doThrow(new SQLException("connection lost", "08006")).when(connection).setAutoCommit(true);

        var failure = assertThrows(UnitFailedException.class, () -> database.run(UNIT, UNIT_TIMEOUT));

        assertEquals("23505", failure.sqlState());
    }

    @Test
    void rollbackFailureDoesNotHideTheUnitFailure() throws SQLException {
        doThrow(new SQLException("boom", "23505")).when(call).execute();
        doThrow(new SQLException("connection lost", "08006")).when(connection).rollback();

        var failure = assertThrows(UnitFailedException.class, () -> database.run(UNIT, UNIT_TIMEOUT));

        assertEquals("23505", failure.sqlState());
    }

    @Test
    void connectionThatCannotStartATransactionIsReportedAsDatabaseUnavailable() throws SQLException {
        doThrow(new SQLException("closed", "08003")).when(connection).setAutoCommit(false);

        var failure = assertThrows(MigrationException.class, () -> database.run(UNIT, UNIT_TIMEOUT));

        assertEquals(MigrationException.Code.DATABASE_UNAVAILABLE, failure.code());
        assertTrue(failure.getMessage().contains("08003"));
    }

    @Test
    void closeClosesTheConnectionAndToleratesAFailure() throws SQLException {
        database.close();
        verify(connection).close();

        doThrow(new SQLException("already closed")).when(connection).close();
        database.close();
    }
}
