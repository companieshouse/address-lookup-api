package uk.gov.companieshouse.addresslookup.lambda.upload.apply;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.DatasetCatalog;

/**
 * The loader reads the live catalog over JDBC, so the connection is mocked and only the mapping and
 * the drift/SRID refusals are asserted here; the queries themselves are proved by UploadCouApplyIT.
 */
final class TableSchemaLoadTest {
    private static final Dataset DATASET = Dataset.ADD_GB_BUILTADDRESS;
    private static final DatasetCatalog.Table TABLE = DatasetCatalog.table(DATASET);

    @Test
    void loadsTheRealColumnsAndSridFromTheCatalog() throws Exception {
        var names = catalogNames();
        var columns = statementReturning(columnRows(names));
        var srid = statementReturning(sridRow(27700));
        var connection = connectionReturning(columns, srid);

        var schema = TableSchema.load(connection, DATASET);

        assertEquals(DATASET, schema.dataset());
        assertEquals("os_data." + TABLE.physical(), schema.table());
        assertEquals(TABLE.key(), schema.keyColumn());
        assertEquals(27700, schema.srid());
        assertEquals(names.size(), schema.columns().size());
        assertEquals(names.getFirst(), schema.columns().getFirst().name());
        assertEquals("release_id", schema.columns().getLast().name());
        assertTrue(schema.columns().getFirst().notNull());
        assertFalse(schema.columns().getLast().notNull());
        verify(columns).setString(1, "os_data." + TABLE.physical());
        verify(srid).setString(1, TABLE.physical());
    }

    @Test
    void aTableThatDriftsFromThePinnedCatalogIsRejected() throws Exception {
        var drifted = new ArrayList<>(catalogNames());
        drifted.removeLast();
        var connection = connectionReturning(statementReturning(columnRows(drifted)));

        var e =
                assertThrows(
                        IllegalStateException.class, () -> TableSchema.load(connection, DATASET));
        assertEquals(
                "Table os_data." + TABLE.physical() + " does not match the pinned catalog (schema drift)",
                e.getMessage());
    }

    @Test
    void aTableWithoutARecordedGeometrySridIsRejected() throws Exception {
        var missing = mock(ResultSet.class);
        when(missing.next()).thenReturn(false);
        var connection =
                connectionReturning(statementReturning(columnRows(catalogNames())), statementReturning(missing));

        var e =
                assertThrows(
                        IllegalStateException.class, () -> TableSchema.load(connection, DATASET));
        assertEquals("No geometry SRID recorded for os_data." + TABLE.physical(), e.getMessage());
    }

    @Test
    void anUnsupportedSridIsRejected() throws Exception {
        var connection =
                connectionReturning(
                        statementReturning(columnRows(catalogNames())), statementReturning(sridRow(4326)));

        var e =
                assertThrows(
                        IllegalStateException.class, () -> TableSchema.load(connection, DATASET));
        assertEquals("Unsupported SRID 4326 on os_data." + TABLE.physical(), e.getMessage());
    }

    private static List<String> catalogNames() {
        var names = new ArrayList<>(List.of(TABLE.header().split(",")));
        names.add("release_id");
        return names;
    }

    private static Connection connectionReturning(PreparedStatement... statements) throws Exception {
        var connection = mock(Connection.class);
        var calls = new AtomicInteger();
        when(connection.prepareStatement(anyString()))
                .thenAnswer(
                        invocation -> statements[Math.min(calls.getAndIncrement(), statements.length - 1)]);
        return connection;
    }

    private static PreparedStatement statementReturning(ResultSet rows) throws Exception {
        var statement = mock(PreparedStatement.class);
        when(statement.executeQuery()).thenReturn(rows);
        return statement;
    }

    private static ResultSet columnRows(List<String> names) throws Exception {
        var rows = mock(ResultSet.class);
        var position = new int[]{-1};
        when(rows.next()).thenAnswer(invocation -> ++position[0] < names.size());
        when(rows.getString("attname")).thenAnswer(invocation -> names.get(position[0]));
        when(rows.getString("type")).thenReturn("text");
        // Only the first column (the key) is NOT NULL, so the flag must be read per row.
        when(rows.getBoolean("attnotnull")).thenAnswer(invocation -> position[0] == 0);
        return rows;
    }

    private static ResultSet sridRow(int srid) throws Exception {
        var rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true);
        when(rows.getInt("srid")).thenReturn(srid);
        return rows;
    }
}
