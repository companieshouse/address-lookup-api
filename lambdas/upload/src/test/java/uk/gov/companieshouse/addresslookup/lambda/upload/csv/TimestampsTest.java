package uk.gov.companieshouse.addresslookup.lambda.upload.csv;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import org.junit.jupiter.api.Test;

/** Every timestamp spelling the OS seed files and manifests use, normalised to UTC. */
class TimestampsTest {
    @Test
    void parsesSeedFilesSpaceFormatAsUtc() {
        assertEquals(Instant.parse("2026-12-01T10:15:00Z"), Timestamps.parse("2026-12-01 10:15:00"));
    }

    @Test
    void parsesIsoWithFractionalSecondsAndOffset() {
        assertEquals(Instant.parse("2026-12-01T10:15:00.500Z"), Timestamps.parse("2026-12-01T10:15:00.5Z"));
        assertEquals(Instant.parse("2026-12-01T08:15:00Z"), Timestamps.parse("2026-12-01T10:15:00+02:00"));
    }

    @Test
    void parsesDateOnlyAsMidnightUtc() {
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), Timestamps.parse("2026-12-01"));
    }

    @Test
    void rejectsAnythingElse() {
        assertThrows(DateTimeParseException.class, () -> Timestamps.parse("yesterday"));
    }
}
