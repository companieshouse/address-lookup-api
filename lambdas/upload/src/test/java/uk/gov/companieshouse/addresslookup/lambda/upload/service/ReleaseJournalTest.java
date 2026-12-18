package uk.gov.companieshouse.addresslookup.lambda.upload.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Upload's position is the tail of release_history, found by the database, not by reading every row. */
class ReleaseJournalTest {
    private static final LocalDate D1 = LocalDate.of(2026, 12, 1);
    private static final Instant APPLIED_AT = Instant.parse("2026-12-02T03:40:00Z");

    private final Connection connection = mock(Connection.class);
    private final PreparedStatement statement = mock(PreparedStatement.class);
    private final ResultSet rows = mock(ResultSet.class);

    @Test
    void emptyHistoryHasNoPosition() throws Exception {
        stubTail(null, null, null);

        var state = ReleaseJournal.read(connection);

        assertNull(state.lastAppliedTarget());
        assertNull(state.lastAppliedReleaseId());
        assertNull(state.lastAppliedAt());
    }

    @Test
    void readsTheTailAndTheLatestAppliedAt() throws Exception {
        stubTail("r2", D1, APPLIED_AT);

        var state = ReleaseJournal.read(connection);

        assertEquals(D1, state.lastAppliedTarget());
        assertEquals("r2", state.lastAppliedReleaseId());
        assertEquals(APPLIED_AT, state.lastAppliedAt());
    }

    @Test
    void theTailIsOrderedByTargetThenAppliedAtThenReleaseIdAndLimitedToOneRow() throws Exception {
        stubTail("r2", D1, APPLIED_AT);

        ReleaseJournal.read(connection);

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(
                sql.getValue().contains("ORDER BY target::date DESC, applied_at DESC, release_id DESC LIMIT 1"),
                sql.getValue());
    }

    @Test
    void appliedLooksUpOnlyTheGivenReleaseIds() throws Exception {
        var array = mock(Array.class);
        when(connection.createArrayOf(eq("text"), any())).thenReturn(array);
        when(connection.prepareStatement(contains("release_id = ANY(?)"))).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString(1)).thenReturn("r1");

        var applied = ReleaseJournal.applied(connection, List.of("r1", "r3"));

        assertEquals(Set.of("r1"), applied);
        var ids = ArgumentCaptor.forClass(Object[].class);
        verify(connection).createArrayOf(eq("text"), ids.capture());
        assertEquals(List.of("r1", "r3"), List.of(ids.getValue()));
        verify(statement).setArray(1, array);
        verify(array).free();
    }

    @Test
    void appliedWithNoReleaseIdsQueriesNothing() throws Exception {
        assertEquals(Set.of(), ReleaseJournal.applied(connection, List.of()));
        verifyNoInteractions(connection);
    }

    private void stubTail(String releaseId, LocalDate target, Instant appliedAt) throws Exception {
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getString("release_id")).thenReturn(releaseId);
        when(rows.getDate("target")).thenReturn(target == null ? null : Date.valueOf(target));
        when(rows.getTimestamp("last_applied_at")).thenReturn(appliedAt == null ? null : Timestamp.from(appliedAt));
    }
}
