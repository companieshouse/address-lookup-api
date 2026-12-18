package uk.gov.companieshouse.addresslookup.lambda.upload.apply;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.CouRejectedException;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.DatasetLoad;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.CouRelease;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.Preconditions;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.ReleaseJournal;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.UploadManifest;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.OrderSummary;

/** The transaction boundary and the lock and chain guards; the SQL itself is proved by UploadCouApplyIT. */
class CouApplierTest {
    private static final LocalDate TARGET = LocalDate.of(2026, 11, 30);

    private final Connection connection = mock(Connection.class);
    private final CouRelease cou = mock(CouRelease.class);
    private final SQLException failure = new SQLException("lock failed", "08006");
    private MockedStatic<Preconditions> preconditions;
    private MockedStatic<ReleaseJournal> journal;

    @BeforeEach
    void mockStatics() {
        preconditions = mockStatic(Preconditions.class);
        journal = mockStatic(ReleaseJournal.class);
    }

    @AfterEach
    void closeStatics() {
        preconditions.close();
        journal.close();
    }

    @Test
    void failedRollbackIsSuppressedSoTheOriginalFailureSurfaces() throws Exception {
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenThrow(failure);
        var rollbackFailure = new SQLException("connection gone");
        doThrow(rollbackFailure).when(connection).rollback();

        var thrown = assertThrows(SQLException.class, this::apply);

        assertSame(failure, thrown);
        assertArrayEquals(new Throwable[]{rollbackFailure}, thrown.getSuppressed());
        var order = inOrder(connection);
        order.verify(connection).setAutoCommit(false);
        order.verify(connection).rollback();
        order.verify(connection).setAutoCommit(true);
    }

    @Test
    void failedAutoCommitRestoreIsSuppressedToo() throws Exception {
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenThrow(failure);
        var restoreFailure = new SQLException("connection gone");
        doThrow(restoreFailure).when(connection).setAutoCommit(true);

        var thrown = assertThrows(SQLException.class, this::apply);

        assertSame(failure, thrown);
        assertArrayEquals(new Throwable[]{restoreFailure}, thrown.getSuppressed());
    }

    @Test
    void rejectsANonPositiveBatchSize() {
        assertThrows(IllegalArgumentException.class, () -> new CouApplier(connection, 0));
    }

    @Test
    void busyWhenAnotherApplyOrFullLoadUnitHoldsTheReleaseLock() throws Exception {
        stubTimeoutsAndLock(false);

        var outcome = new CouApplier(connection, 500).apply(cou, List.of(), "previous", TARGET);

        assertEquals(CouApplier.Outcome.BUSY, outcome);
        verify(connection).rollback();
        verify(connection).setAutoCommit(true);
        // No wait on the lock: nothing else is read once it is refused.
        preconditions.verifyNoInteractions();
        journal.verifyNoInteractions();
    }

    @Test
    void busyWhenAFullLoadIsInProgressEvenThoughTheLockIsFree() throws Exception {
        stubTimeoutsAndLock(true);
        preconditions.when(() -> Preconditions.fullLoadInProgress(connection)).thenReturn(true);

        var outcome = new CouApplier(connection, 500).apply(cou, List.of(), "previous", TARGET);

        assertEquals(CouApplier.Outcome.BUSY, outcome);
        verify(connection).rollback();
        journal.verifyNoInteractions();
    }

    @Test
    void boundsEveryStatementAndAnyIdleGapInsideTheTransaction() throws Exception {
        var timeouts = stubTimeoutsAndLock(false);

        new CouApplier(connection, 500).apply(cou, List.of(), "previous", TARGET);

        verify(timeouts).setString(1, CouApplier.STATEMENT_TIMEOUT);
        verify(timeouts).setString(2, CouApplier.IDLE_IN_TRANSACTION_TIMEOUT);
        verify(timeouts).execute();
    }

    @Test
    void staleWhenTheChainMovedToANewerTarget() throws Exception {
        stubLockedChain(new ReleaseJournal.State(TARGET.plusDays(1), "newer", null));

        var outcome = new CouApplier(connection, 500).apply(cou, List.of(), "previous", TARGET);

        assertEquals(CouApplier.Outcome.STALE, outcome);
        verify(connection).rollback();
        verify(connection).setAutoCommit(true);
    }

    @Test
    void staleWhenTheTailIsAnotherReleaseWithTheSameTarget() throws Exception {
        stubLockedChain(new ReleaseJournal.State(TARGET, "another", null));

        var outcome = new CouApplier(connection, 500).apply(cou, List.of(), "previous", TARGET);

        assertEquals(CouApplier.Outcome.STALE, outcome);
    }

    @Test
    void anIncompleteReleaseIsRejectedAsInvalidAndRolledBack() throws Exception {
        var releaseId = UUID.randomUUID();
        var manifest = manifestAfterTarget(releaseId);
        var version = new KeyLayout.PackageVersion(KeyLayout.Feed.DAILY_COU, "26088", releaseId.toString());
        var release = CouRelease.ready(version, manifest, Map.of());

        stubLockedChain(new ReleaseJournal.State(TARGET, "previous", null));
        preconditions.when(() -> Preconditions.check(connection)).thenReturn(Optional.empty());
        when(connection.prepareStatement(contains("data_package_manifest")))
                .thenReturn(mock(PreparedStatement.class));
        when(connection.prepareStatement(contains("import_ledger"))).thenReturn(mock(PreparedStatement.class));
        var completeness = mock(PreparedStatement.class);
        var problems = mock(ResultSet.class);
        when(connection.prepareStatement(contains("check_release_completeness"))).thenReturn(completeness);
        when(completeness.executeQuery()).thenReturn(problems);
        when(problems.next()).thenReturn(true, true, false);
        when(problems.getString("dataset")).thenReturn("add_gb_builtaddress");
        when(problems.getString("file")).thenReturn("add_gb_builtaddress.csv");
        when(problems.getString("status")).thenReturn("ROW_COUNT_MISMATCH");
        when(problems.getString("expected_rows")).thenReturn("10");
        when(problems.getString("loaded_rows")).thenReturn("9");

        var applier = new CouApplier(connection, 500);
        var noLoads = List.<DatasetLoad>of();
        var e = assertThrows(
                CouRejectedException.class, () -> applier.apply(release, noLoads, "previous", TARGET));

        assertEquals(ReasonCode.INVALID_COU, e.reasonCode());
        assertTrue(e.getMessage().contains("release incomplete"), e.getMessage());
        assertTrue(
                e.getMessage()
                        .contains("add_gb_builtaddress/add_gb_builtaddress.csv=ROW_COUNT_MISMATCH (expected 10, loaded 9)"),
                e.getMessage());
        verify(connection).rollback();
        verify(connection).setAutoCommit(true);
    }

    @Test
    void preconditionFailingUnderTheLockIsRejectedAndRolledback() throws Exception {
        // A COU after TARGET, so only the precondition stops it under the lock.
        when(cou.manifest()).thenReturn(manifestAfterTarget(UUID.randomUUID()));
        stubLockedChain(new ReleaseJournal.State(TARGET, "previous", null));
        preconditions.when(() -> Preconditions.check(connection)).thenReturn(Optional.of(ReasonCode.NO_FULL_LOADED));

        var e = assertThrows(CouRejectedException.class, this::apply);

        assertEquals(ReasonCode.NO_FULL_LOADED, e.reasonCode());
        assertTrue(e.getMessage().contains("precondition failed under the release lock"), e.getMessage());
        verify(connection).rollback();
        verify(connection).setAutoCommit(true);
    }

    /** A COU one day after TARGET, so the guard under the lock lets it through. */
    private static UploadManifest manifestAfterTarget(UUID releaseId) {
        var summaries = new EnumMap<Dataset, OrderSummary>(Dataset.class);
        for (var dataset : Dataset.values())
            summaries.put(
                    dataset,
                    new OrderSummary(
                            dataset.datasetName().replace('_', '-'),
                            "http://www.opengis.net/def/crs/EPSG/0/27700",
                            "1.0",
                            TARGET,
                            TARGET.plusDays(1),
                            0));
        return new UploadManifest(releaseId, TARGET.plusDays(1), "26088", "v1", summaries);
    }

    /** The timeouts statement, and the try-lock answering {@code locked}. */
    private PreparedStatement stubTimeoutsAndLock(boolean locked) throws SQLException {
        when(connection.getAutoCommit()).thenReturn(true);
        var timeouts = mock(PreparedStatement.class);
        when(connection.prepareStatement(contains("set_config"))).thenReturn(timeouts);
        var lock = mock(PreparedStatement.class);
        var lockRows = mock(ResultSet.class);
        when(connection.prepareStatement(contains("pg_try_advisory_xact_lock"))).thenReturn(lock);
        when(lock.executeQuery()).thenReturn(lockRows);
        when(lockRows.next()).thenReturn(true);
        when(lockRows.getBoolean(1)).thenReturn(locked);
        return timeouts;
    }

    /** The lock is taken, no FULL load is in progress, and release_history ends at {@code tail}. */
    private void stubLockedChain(ReleaseJournal.State tail) throws SQLException {
        stubTimeoutsAndLock(true);
        preconditions.when(() -> Preconditions.fullLoadInProgress(connection)).thenReturn(false);
        journal.when(() -> ReleaseJournal.read(connection)).thenReturn(tail);
    }

    private void apply() throws SQLException {
        new CouApplier(connection, 500).apply(cou, List.of(), "previous", TARGET);
    }
}
