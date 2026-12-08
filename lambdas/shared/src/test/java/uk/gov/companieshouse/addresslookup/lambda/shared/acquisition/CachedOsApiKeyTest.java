package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.List;
import org.junit.jupiter.api.Test;

final class CachedOsApiKeyTest {
    private static final Duration TTL = Duration.ofMinutes(15);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-08T09:00:00Z"));

    @Test
    void readsTheKeyOnConstructionAndReusesItWithinTheTtl() {
        var reads = new ArrayDeque<>(List.of("old-key", "new-key"));
        var key = new CachedOsApiKey(reads::poll, TTL, clock);

        clock.advance(TTL.minusSeconds(1));

        assertEquals("old-key", key.get());
        assertEquals(1, reads.size());
    }

    @Test
    void reReadsTheKeyOnceTheTtlHasPassed() {
        var reads = new ArrayDeque<>(List.of("old-key", "new-key"));
        var key = new CachedOsApiKey(reads::poll, TTL, clock);

        clock.advance(TTL);

        assertEquals("new-key", key.get());
        assertEquals("new-key", key.get());
        assertEquals(0, reads.size());
    }

    @Test
    void failsAtConstructionWhenTheKeyCannotBeRead() {
        assertThrows(
                IllegalStateException.class,
                () -> new CachedOsApiKey(
                        () -> {
                            throw new IllegalStateException("Secret missing");
                        },
                        TTL,
                        clock));
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
