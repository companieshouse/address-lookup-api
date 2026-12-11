package uk.gov.companieshouse.addresslookup;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.persistence.Column;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import uk.gov.companieshouse.addresslookup.entity.RoyalMailAddressLookup;

/** Verifies that the JPA entity maps every column exposed by the shared lookup view. */
class RoyalMailAddressLookupEntityIT extends AddressTestBaseIT {

    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    void entityMapsEveryColumnInTheLookupView() {
        Set<String> viewColumns = Set.copyOf(jdbcTemplate.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = 'address_lookup' AND table_name = 'address_lookup'",
                String.class));
        Set<String> entityColumns = Arrays.stream(RoyalMailAddressLookup.class.getDeclaredFields())
                .filter(field -> !Modifier.isStatic(field.getModifiers()))
                .map(RoyalMailAddressLookupEntityIT::columnName)
                .collect(Collectors.toSet());

        assertEquals(viewColumns, entityColumns,
                "JPA entity fields must map every shared view column and no other columns");
    }

    private static String columnName(Field field) {
        Column column = field.getAnnotation(Column.class);
        return column == null || column.name().isBlank() ? field.getName() : column.name();
    }
}
