package uk.gov.companieshouse.addresslookup.lambda.upload.apply;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ColumnBinderTest {
    private final PreparedStatement statement = mock(PreparedStatement.class);

    @Test
    void bindsEachColumnTypeAsItsJdbcType() throws Exception {
        ColumnBinder.bind(statement, 1, "42", nullable("bigint"));
        ColumnBinder.bind(statement, 2, "12.50", nullable("numeric(9,2)"));
        ColumnBinder.bind(statement, 3, "2026-12-01 10:15:00", nullable("timestamp without time zone"));
        ColumnBinder.bind(statement, 4, "2026-12-01", nullable("date"));
        ColumnBinder.bind(statement, 5, "TRUE", nullable("boolean"));
        ColumnBinder.bind(statement, 6, "text value", nullable("character varying(100)"));
        ColumnBinder.bind(statement, 7, "-32768", nullable("smallint"));
        ColumnBinder.bind(statement, 8, "2147483647", nullable("integer"));
        ColumnBinder.bind(statement, 9, "free text", nullable("text"));

        verify(statement).setLong(1, 42L);
        verify(statement).setBigDecimal(2, new BigDecimal("12.50"));
        verify(statement).setObject(3, LocalDateTime.of(2026, 12, 1, 10, 15));
        verify(statement).setDate(4, Date.valueOf(LocalDate.of(2026, 12, 1)));
        verify(statement).setBoolean(5, true);
        verify(statement).setString(6, "text value");
        verify(statement).setLong(7, -32768L);
        verify(statement).setLong(8, 2147483647L);
        verify(statement).setString(9, "free text");
    }

    @Test
    void bindsNullAsSqlNullWhereTheColumnAllowsIt() throws Exception {
        ColumnBinder.bind(statement, 1, null, nullable("integer"));
        ColumnBinder.bindCoordinate(statement, 2, null, false);

        verify(statement).setNull(1, Types.NULL);
        verify(statement).setNull(2, Types.DOUBLE);
    }

    @Test
    void rejectsNullInANotNullColumn() {
        var column = new TableSchema.Column("postcode", "character varying(8)", true);

        var e = assertThrows(IllegalArgumentException.class, () -> ColumnBinder.bind(statement, 1, null, column));

        assertEquals("NULL where a value is required", e.getMessage());
    }

    @Test
    void rejectsAMissingCoordinateWhenTheGeometryIsRequired() {
        var e = assertThrows(
                IllegalArgumentException.class, () -> ColumnBinder.bindCoordinate(statement, 1, null, true));

        assertEquals("NULL where the geometry requires a value", e.getMessage());
    }

    @ParameterizedTest
    @CsvSource({
            "secret-1, integer, not a valid integer",
            "secret-2, 'numeric(9,2)', not a valid numeric",
            "secret-3, timestamp without time zone, not a valid timestamp",
            "secret-4, date, not a valid date",
            "Y, boolean, not a valid boolean",
            "32768, smallint, out of range for smallint",
            "2147483648, integer, out of range for integer",
            "-2147483649, integer, out of range for integer",
            "9223372036854775808, bigint, not a valid bigint",
            "12345.67, 'numeric(6,2)', 'too large for numeric(6,2)'",
            "9999.995, 'numeric(6,2)', 'too large for numeric(6,2)'",
            "123456789, 'character varying(8)', longer than 8 characters"
    })
    void rejectsAValueTheColumnCannotTakeWithoutEchoingIt(String value, String type, String message) {
        var column = nullable(type);

        var e = assertThrows(IllegalArgumentException.class, () -> ColumnBinder.bind(statement, 1, value, column));

        assertEquals(message, e.getMessage());
        assertFalse(e.getMessage().contains(value));
    }

    @ParameterizedTest
    @CsvSource({
            "1234.56, 'numeric(6,2)'",
            "9999.994, 'numeric(6,2)'",
            "0.001, 'numeric(3,2)'",
            "-9999.99, 'numeric(6,2)'",
            "123456789012, numeric"
    })
    void acceptsANumericThatFitsAfterPostgresRounding(String value, String type) throws Exception {
        ColumnBinder.bind(statement, 1, value, nullable(type));

        verify(statement).setBigDecimal(1, new BigDecimal(value));
    }

    @Test
    void countsVarcharLengthInCharactersNotUtf16Units() throws Exception {
        // Two characters outside the BMP: four UTF-16 units, but only two characters to Postgres.
        String twoCharacters = "\uD83C\uDFE0\uD83C\uDFE0";

        ColumnBinder.bind(statement, 1, twoCharacters, nullable("character varying(2)"));

        verify(statement).setString(1, twoCharacters);
    }

    @Test
    void rejectsAnUnparsableCoordinateWithoutEchoingIt() {
        var e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> ColumnBinder.bindCoordinate(statement, 1, "east-ish", false));

        assertEquals("not a valid coordinate", e.getMessage());
    }

    @Test
    void failsLoudlyOnAColumnTypeTheTablesDoNotUse() {
        var jsonb = nullable("jsonb");

        assertThrows(IllegalStateException.class, () -> ColumnBinder.bind(statement, 1, "{}", jsonb));
    }

    private static TableSchema.Column nullable(String type) {
        return new TableSchema.Column("column", type, false);
    }
}
