package uk.gov.companieshouse.addresslookup.lambda.upload.csv;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;

/**
 * Parses the timestamp and date strings of an OS CSV. The seed files use {@code yyyy-MM-dd HH:mm:ss};
 * ISO {@code T}, fractional seconds and an offset or {@code Z} are also accepted, normalised to UTC
 * for ordering. The database does the final cast.
 */
public final class Timestamps {
    private Timestamps() {}

    /** @throws DateTimeParseException when the value is not a recognisable timestamp or date */
    public static Instant parse(String value) {
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException _) {
            try {
                return LocalDateTime.parse(value.replace(' ', 'T')).toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException _) {
                return LocalDate.parse(value).atStartOfDay().toInstant(ZoneOffset.UTC);
            }
        }
    }
}
