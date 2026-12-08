package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * Holds the OS API key for a warm execution environment and re-reads it once the TTL has passed, so a rotated key is
 * picked up without waiting for a cold start. The first read happens on construction, so a missing key fails at cold
 * start.
 */
final class CachedOsApiKey implements Supplier<String> {
    static final Duration TTL = Duration.ofMinutes(15);

    private final Supplier<String> loader;
    private final Duration ttl;
    private final Clock clock;
    private String key;
    private Instant expiresAt;

    CachedOsApiKey(Supplier<String> loader, Duration ttl, Clock clock) {
        this.loader = loader;
        this.ttl = ttl;
        this.clock = clock;
        refresh();
    }

    @Override
    public synchronized String get() {
        if (!clock.instant().isBefore(expiresAt)) {
            refresh();
        }
        return key;
    }

    private void refresh() {
        key = loader.get();
        expiresAt = clock.instant().plus(ttl);
    }
}
