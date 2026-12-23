package uk.gov.companieshouse.addresslookup.lambda.upload.apply;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.CollapsedRow;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.CouRejectedException;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.Operation;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.RowCodec;
import uk.gov.companieshouse.release.model.Dataset;

/**
 * The writer's own decisions: chunking under the bind-parameter cap, what each statement binds, and
 * how a value or state the table refuses becomes a bad-COU rejection. The SQL against a real
 * database is proved by UploadCouApplyIT.
 */
class TableWriterTest {
    private static final Instant FROM = Instant.parse("2026-12-01T00:00:00Z");
    private static final String GEOMETRY_SQL = "ST_SetSRID(ST_MakePoint(?, ?), 27700)";
    private static final TableSchema SCHEMA =
            new TableSchema(
                    Dataset.ADD_GB_BUILTADDRESS,
                    "os_data.add_gb_builtaddress",
                    "uprn",
                    TableSchema.SRID_OS_GB,
                    List.of(
                            new TableSchema.Column("uprn", "bigint", false),
                            new TableSchema.Column("easting", "integer", false),
                            new TableSchema.Column("northing", "integer", false),
                            new TableSchema.Column("geometry", "geometry", false),
                            new TableSchema.Column("street", "character varying", false),
                            new TableSchema.Column("release_id", "text", false)));

    /** As SCHEMA, but street and the geometry are NOT NULL while the coordinate columns are not. */
    private static final TableSchema REQUIRED_SCHEMA =
            new TableSchema(
                    Dataset.ADD_GB_BUILTADDRESS,
                    "os_data.add_gb_builtaddress",
                    "uprn",
                    TableSchema.SRID_OS_GB,
                    List.of(
                            new TableSchema.Column("uprn", "bigint", true),
                            new TableSchema.Column("easting", "integer", false),
                            new TableSchema.Column("northing", "integer", false),
                            new TableSchema.Column("geometry", "geometry", true),
                            new TableSchema.Column("street", "character varying", true),
                            new TableSchema.Column("release_id", "text", true)));

    private final Connection connection = mock(Connection.class);
    private final PreparedStatement statement = mock(PreparedStatement.class);

    @Test
    void rejectsANonPositiveBatchSize() {
        assertThrows(IllegalArgumentException.class, () -> new TableWriter(connection, SCHEMA, 0));
    }

    @Test
    void rejectsASchemaWithoutTheCoordinateColumns() {
        var noCoordinates =
                new TableSchema(
                        Dataset.ADD_GB_BUILTADDRESS,
                        "os_data.no_coordinates",
                        "uprn",
                        TableSchema.SRID_OS_GB,
                        List.of(new TableSchema.Column("uprn", "bigint", false)));

        var e = assertThrows(IllegalStateException.class, () -> new TableWriter(connection, noCoordinates, 10));

        assertEquals("Coordinate columns missing from os_data.no_coordinates", e.getMessage());
    }

    @Test
    void deletingNoKeysTouchesNothing() throws Exception {
        var writer = new TableWriter(connection, SCHEMA, 10);

        assertEquals(0, writer.delete(List.of()));
        verifyNoInteractions(connection);
    }

    @Test
    void deletesEveryKeyInOneArrayRegardlessOfTheUpsertBatchSize() throws Exception {
        var writer = new TableWriter(connection, SCHEMA, 2);
        var array = mock(Array.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(connection.createArrayOf(eq("bigint"), any())).thenReturn(array);
        when(statement.executeUpdate()).thenReturn(4);

        long deleted = writer.delete(List.of(1L, 2L, 3L, 4L, 5L));

        assertEquals(4, deleted);
        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertEquals("DELETE FROM os_data.add_gb_builtaddress WHERE \"uprn\" = ANY(?)", sql.getValue());
        var chunk = ArgumentCaptor.forClass(Object[].class);
        verify(connection).createArrayOf(eq("bigint"), chunk.capture());
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L), List.of(chunk.getValue()));
        verify(statement).setArray(1, array);
        verify(array).free();
    }

    @Test
    void splitsDeletesBeyondTheDeleteChunkAndSumsTheRowsGone() throws Exception {
        var writer = new TableWriter(connection, SCHEMA, 2);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(connection.createArrayOf(eq("bigint"), any())).thenReturn(mock(Array.class));
        when(statement.executeUpdate()).thenReturn(TableWriter.DELETE_CHUNK_SIZE, 1);
        var keys = LongStream.rangeClosed(1, TableWriter.DELETE_CHUNK_SIZE + 1L).boxed().toList();

        long deleted = writer.delete(keys);

        assertEquals(TableWriter.DELETE_CHUNK_SIZE + 1L, deleted);
        var chunks = ArgumentCaptor.forClass(Object[].class);
        verify(connection, times(2)).createArrayOf(eq("bigint"), chunks.capture());
        assertEquals(TableWriter.DELETE_CHUNK_SIZE, chunks.getAllValues().get(0).length);
        assertEquals(1, chunks.getAllValues().get(1).length);
    }

    /** One result row per input row: {@code inserted} marks the genuine inserts, as old IS NULL does. */
    private record ResultRow(long key, boolean inserted) {}

    private static ResultSet rows(ResultRow... resultRows) throws SQLException {
        var result = mock(ResultSet.class);
        var position = new int[]{-1};
        when(result.next()).thenAnswer(invocation -> ++position[0] < resultRows.length);
        when(result.getBoolean("inserted")).thenAnswer(invocation -> resultRows[position[0]].inserted());
        when(result.getLong(1)).thenAnswer(invocation -> resultRows[position[0]].key());
        return result;
    }

    private static CollapsedRow row(
            String uprn, String easting, String northing, String street, String changetype) {
        return new CollapsedRow(
                FROM,
                Operation.UPSERT,
                changetype,
                RowCodec.encode(new String[]{uprn, easting, northing, street}));
    }

    @Test
    void upsertsBindEveryColumnAndCountInsertsAgainstNewRows() throws Exception {
        var writer = new TableWriter(connection, SCHEMA, 3);
        var second = mock(PreparedStatement.class);
        var firstRows =
                rows(
                        new ResultRow(1, true),
                        new ResultRow(2, false),
                        new ResultRow(3, false));
        var secondRows = rows(new ResultRow(4, false));
        when(connection.prepareStatement(anyString())).thenReturn(statement, second);
        when(statement.executeQuery()).thenReturn(firstRows);
        when(second.executeQuery()).thenReturn(secondRows);

        var counts =
                writer.upsert(
                        List.of(
                                Map.entry(1L, row("42", "100", "200", "High Street", "New")),
                                Map.entry(2L, row("43", "101", "201", "Low Street", "Modified Attributes")),
                                Map.entry(3L, row("44", "102", "202", "Middle Street", "New"))),
                        "rel-1");
        // A later chunk accumulates onto the same totals.
        var total =
                counts.plus(
                        writer.upsert(
                                List.of(Map.entry(4L, row("45", "103", "203", "Elsewhere", "New"))), "rel-1"));

        assertEquals(1, total.inserted());
        assertEquals(2, total.newAlreadyPresent());
        // First row: uprn, easting, northing as CSV values, then the rebuilt point, street, release.
        verify(statement).setLong(1, 42L);
        verify(statement).setLong(2, 100L);
        verify(statement).setLong(3, 200L);
        verify(statement).setDouble(4, 100.0);
        verify(statement).setDouble(5, 200.0);
        verify(statement).setString(6, "High Street");
        verify(statement).setString(7, "rel-1");
    }

    @Test
    void capsTheUpsertChunkSoOneStatementStaysUnderTheBindLimit() throws Exception {
        // 65535 bind parameters over 7 per row allows 9362 rows; the batch size wins when smaller.
        var writer = new TableWriter(connection, SCHEMA, 4);
        var resultRows = rows(new ResultRow(1, false), new ResultRow(2, false));
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(resultRows);

        writer.upsert(
                List.of(
                        Map.entry(1L, row("1", "1", "1", "a", "New")),
                        Map.entry(2L, row("2", "2", "2", "b", "New")),
                        Map.entry(3L, row("3", "3", "3", "c", "New")),
                        Map.entry(4L, row("4", "4", "4", "d", "New")),
                        Map.entry(5L, row("5", "5", "5", "e", "New"))),
                "rel-1");

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, times(2)).prepareStatement(sql.capture());
        assertEquals(4, tupleCount(sql.getAllValues().get(0)));
        assertEquals(1, tupleCount(sql.getAllValues().get(1)));
    }

    @Test
    void fullChunkSqlConflictsOnTheKeyAndNeverUpdatesIt() throws Exception {
        var writer = new TableWriter(connection, SCHEMA, 10);
        var resultRows = rows(new ResultRow(1, true), new ResultRow(2, true));
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(resultRows);

        writer.upsert(
                List.of(
                        Map.entry(1L, row("1", "1", "1", "a", "New")),
                        Map.entry(2L, row("2", "2", "2", "b", "New"))),
                "rel-1");

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        var text = sql.getValue();
        assertTrue(text.contains(GEOMETRY_SQL));
        assertTrue(text.contains("ON CONFLICT (uprn) DO UPDATE SET"));
        assertTrue(text.contains("\"street\"=EXCLUDED.\"street\""));
        assertFalse(text.contains("\"uprn\"=EXCLUDED"), "the conflict key must not be updated");
        assertTrue(text.endsWith("RETURNING uprn, (old.uprn IS NULL) AS inserted"), text);
    }

    @Test
    void rejectsAValueTheColumnTypeRefusesWithoutEchoingIt() throws Exception {
        var writer = new TableWriter(connection, SCHEMA, 10);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        var rows = List.of(Map.entry(42L, row("42", "abc", "200", "High Street", "New")));

        var e = assertThrows(CouRejectedException.class, () -> writer.upsert(rows, "rel-1"));

        assertEquals(ReasonCode.INVALID_COU, e.reasonCode());
        assertTrue(e.getMessage().contains("key 42: column easting is not a valid integer"), e.getMessage());
        assertFalse(e.getMessage().contains("abc"), "the value must never appear in the rejection");
    }

    @Test
    void rejectsNullInANotNullColumnNamingTheKeyAndColumn() throws Exception {
        var writer = new TableWriter(connection, REQUIRED_SCHEMA, 10);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        var rows = List.of(Map.entry(42L, row("42", "100", "200", null, "New")));

        var e = assertThrows(CouRejectedException.class, () -> writer.upsert(rows, "rel-1"));

        assertEquals(ReasonCode.INVALID_COU, e.reasonCode());
        assertTrue(
                e.getMessage().contains("key 42: column street is NULL where a value is required"), e.getMessage());
    }

    @Test
    void rejectsAMissingCoordinateOfARequiredGeometryNamingTheCoordinate() throws Exception {
        var writer = new TableWriter(connection, REQUIRED_SCHEMA, 10);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        var rows = List.of(Map.entry(42L, row("42", "100", null, "High Street", "New")));

        var e = assertThrows(CouRejectedException.class, () -> writer.upsert(rows, "rel-1"));

        assertTrue(
                e.getMessage().contains("key 42: column northing is NULL where the geometry requires a value"),
                e.getMessage());
    }

    @Test
    void turnsADataExceptionSqlStateIntoABadCouRejection() throws Exception {
        var writer = new TableWriter(connection, SCHEMA, 10);
        var dataError = new SQLException("row quotes the secret value", "22002");
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenThrow(dataError);
        var rows = List.of(Map.entry(1L, row("1", "1", "1", "a", "New")));

        var e = assertThrows(CouRejectedException.class, () -> writer.upsert(rows, "rel-1"));

        assertEquals(ReasonCode.INVALID_COU, e.reasonCode());
        assertTrue(e.getMessage().contains("SQLState 22002"), e.getMessage());
        assertFalse(e.getMessage().contains("secret"), "the driver message must not be echoed");
        assertSame(dataError, e.getCause());
    }

    @Test
    void rethrowsAnyOtherSqlStateUnchangedForTheCallerToHandle() throws Exception {
        var writer = new TableWriter(connection, SCHEMA, 10);
        var infrastructure = new SQLException("connection gone", "08006");
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenThrow(infrastructure);

        var thrown =
                assertThrows(
                        SQLException.class,
                        () -> writer.upsert(List.of(Map.entry(1L, row("1", "1", "1", "a", "New"))), "rel-1"));

        assertSame(infrastructure, thrown);
    }

    private static int tupleCount(String sql) {
        int count = 0;
        int at = sql.indexOf(GEOMETRY_SQL);
        while (at >= 0) {
            count++;
            at = sql.indexOf(GEOMETRY_SQL, at + GEOMETRY_SQL.length());
        }
        return count;
    }
}
