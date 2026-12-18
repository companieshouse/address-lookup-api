package uk.gov.companieshouse.addresslookup.lambda.upload.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.DatasetCatalog;

/** The precondition queries run against the live database before anything is applied. */
class PreconditionsTest {
    private final Connection connection = mock(Connection.class);

    @Test
    void noRecordedReleaseMeansNothingWasEverFullyLoaded() throws Exception {
        var statement1 = existsReturning(false);
        when(connection.prepareStatement(contains("release_history"))).thenReturn(statement1);

        var reason = Preconditions.check(connection);

        assertEquals(ReasonCode.NO_FULL_LOADED, reason.orElseThrow());
        // The key query must not run once the release check has already failed.
        verify(connection, never()).prepareStatement(contains("pg_constraint"));
    }

    @Test
    void anActiveTableWithoutItsCatalogPrimaryKeyNeedsAttention() throws Exception {
        var statement2 = existsReturning(true);
        when(connection.prepareStatement(contains("release_history"))).thenReturn(statement2);
        var statement3 = countReturning(1L);
        when(connection.prepareStatement(contains("pg_constraint"))).thenReturn(statement3);
        when(connection.createArrayOf(eq("text"), any())).thenReturn(mock(Array.class));

        var reason = Preconditions.check(connection);

        assertEquals(ReasonCode.ACTIVE_KEYS_MISSING, reason.orElseThrow());
    }

    @Test
    void theKeyCheckCoversAllSixTablesWithTheirCatalogKeys() throws Exception {
        var statement4 = existsReturning(true);
        when(connection.prepareStatement(contains("release_history"))).thenReturn(statement4);
        var statement5 = countReturning(0L);
        when(connection.prepareStatement(contains("pg_constraint"))).thenReturn(statement5);
        when(connection.createArrayOf(eq("text"), any())).thenReturn(mock(Array.class));

        assertTrue(Preconditions.check(connection).isEmpty());

        var arrays = ArgumentCaptor.forClass(Object[].class);
        verify(connection, times(2)).createArrayOf(eq("text"), arrays.capture());
        var tables = Arrays.stream(Dataset.values())
                .map(dataset -> "os_data." + DatasetCatalog.table(dataset).physical())
                .toList();
        var keys = Arrays.stream(Dataset.values()).map(dataset -> DatasetCatalog.table(dataset).key()).toList();
        assertEquals(tables, List.of(arrays.getAllValues().get(0)));
        assertEquals(keys, List.of(arrays.getAllValues().get(1)));
    }

    @Test
    void aFullManifestWithoutItsHistoryRowIsAFullLoadInProgress() throws Exception {
        var statement6 = existsReturning(true);
        when(connection.prepareStatement(contains("mode = 'FULL'"))).thenReturn(statement6);

        assertTrue(Preconditions.fullLoadInProgress(connection));
    }

    @Test
    void noUnrecordedFullManifestMeansNoFullLoadInProgress() throws Exception {
        var statement7 = existsReturning(false);
        when(connection.prepareStatement(contains("mode = 'FULL'"))).thenReturn(statement7);

        assertFalse(Preconditions.fullLoadInProgress(connection));
    }

    private static PreparedStatement existsReturning(boolean exists) throws Exception {
        var statement = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getBoolean(1)).thenReturn(exists);
        return statement;
    }

    private static PreparedStatement countReturning(long count) throws Exception {
        var statement = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getLong(1)).thenReturn(count);
        return statement;
    }
}
