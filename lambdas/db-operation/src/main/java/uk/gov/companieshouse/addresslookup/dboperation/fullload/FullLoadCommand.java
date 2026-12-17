package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import java.util.Arrays;
import java.util.Optional;

/**
 * FULL load operations the pipeline may request, next to the
 * {@link uk.gov.companieshouse.addresslookup.dboperation.flyway.Command} Flyway operations.
 */
public enum FullLoadCommand {
    /** Report progress. Changes nothing, and is always allowed. */
    FULL_STATUS("full-status"),
    /** Run the next unfinished import unit: prepare, one per dataset, then the completeness check. */
    FULL_IMPORT("full-import"),
    /** Run the next unfinished index unit: one per index definition, then record the release. */
    FULL_BUILD_INDEXES("full-build-indexes");

    private final String wireName;

    FullLoadCommand(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    /** Gated by ALLOW_FULL_LOAD. */
    public boolean changesDatabase() {
        return this != FULL_STATUS;
    }

    public static Optional<FullLoadCommand> find(Object value) {
        return Arrays.stream(values()).filter(c -> c.wireName.equals(value)).findFirst();
    }
}
