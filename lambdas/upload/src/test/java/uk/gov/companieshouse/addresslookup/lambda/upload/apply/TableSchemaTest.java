package uk.gov.companieshouse.addresslookup.lambda.upload.apply;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.companieshouse.release.model.Dataset;

/**
 * The writer interpolates these identifiers into its SQL, so a schema carrying anything but plain
 * lowercase names must be refused where it is built, not where it is used.
 */
final class TableSchemaTest {
    private static final List<TableSchema.Column> COLUMNS =
            List.of(new TableSchema.Column("uprn", "bigint", false), new TableSchema.Column("geometry", "geometry", false));

    @Test
    void qualifiedLowerCaseIdentifiersAreAccepted() {
        var schema = schema("os_data.add_gb_builtaddress", "uprn", COLUMNS);
        assertEquals("os_data.add_gb_builtaddress", schema.table());
        assertEquals("uprn", schema.keyColumn());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                    "os_data.add_gb; DROP TABLE os_data.release_history--",
                    "os_data.\"add gb\"",
                    "OS_DATA.ADD_GB",
                    "os_data..add_gb",
                    "os_data.add gb",
                    "os_data.1add_gb",
                    ""
            })
    void unsafeTableNameIsRejected(String table) {
        var e = assertThrows(IllegalStateException.class, () -> schema(table, "uprn", COLUMNS));
        assertEquals("Unsafe table for SQL interpolation: " + table, e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"uprn\" = 1 OR \"1", "UPRN", "up rn", "1uprn", ""})
    void unsafeKeyColumnIsRejected(String keyColumn) {
        var e = assertThrows(IllegalStateException.class, () -> schema("os_data.add_gb_builtaddress", keyColumn, COLUMNS));
        assertEquals("Unsafe key column for SQL interpolation: " + keyColumn, e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"bad-column", "BAD_COLUMN", "bad column", ""})
    void unsafeColumnNameIsRejected(String columnName) {
        var columns = List.of(new TableSchema.Column(columnName, "text", false));
        var e = assertThrows(IllegalStateException.class, () -> schema("os_data.add_gb_builtaddress", "uprn", columns));
        assertEquals("Unsafe column for SQL interpolation: " + columnName, e.getMessage());
    }

    private static TableSchema schema(String table, String keyColumn, List<TableSchema.Column> columns) {
        return new TableSchema(Dataset.ADD_GB_BUILTADDRESS, table, keyColumn, TableSchema.SRID_OS_GB, columns);
    }
}
