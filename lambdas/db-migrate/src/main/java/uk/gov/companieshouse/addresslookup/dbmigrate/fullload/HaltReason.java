package uk.gov.companieshouse.addresslookup.dbmigrate.fullload;

import static uk.gov.companieshouse.addresslookup.dbmigrate.fullload.FullLoadStatus.IN_PROGRESS;
import static uk.gov.companieshouse.addresslookup.dbmigrate.fullload.FullLoadStatus.NEEDS_ATTENTION;

import java.util.Arrays;
import java.util.Optional;

/**
 * Why a FULL load invocation stopped without running its unit, or how the unit failed in an expected
 * way. The constant name is the wire value; each reason fixes the response status.
 */
enum HaltReason {
    FULL_LOAD_DISABLED(NEEDS_ATTENTION),
    /** No FULL has been recorded in release_history yet, so full-status without IDs has nothing to report. */
    NO_FULL_LOADED(NEEDS_ATTENTION),
    IMPORT_INCOMPLETE(NEEDS_ATTENTION),
    ROW_COUNT_MISMATCH(NEEDS_ATTENTION),
    MANIFEST_NOT_FOUND(NEEDS_ATTENTION),
    CSV_NOT_FOUND(NEEDS_ATTENTION),
    SCAN_NOT_CLEAN(NEEDS_ATTENTION),
    SCAN_IN_PROGRESS(IN_PROGRESS),
    INSUFFICIENT_TIME(IN_PROGRESS),
    /**
     * The lock clears once the holder (a COU apply, or the session of a killed invocation) ends, so
     * the Supply Pipeline retries rather than fails.
     */
    RELEASE_LOCKED(IN_PROGRESS, "AL002"),
    COMPLETENESS_FAILED(NEEDS_ATTENTION, "AL001"),
    RELEASE_REJECTED(NEEDS_ATTENTION, "AL003"),
    DUPLICATE_KEY(NEEDS_ATTENTION, "23505"),
    UNIT_TIMEOUT(NEEDS_ATTENTION, "57014");

    private final FullLoadStatus status;
    private final String sqlState;

    HaltReason(FullLoadStatus status) {
        this(status, null);
    }

    HaltReason(FullLoadStatus status, String sqlState) {
        this.status = status;
        this.sqlState = sqlState;
    }

    FullLoadStatus status() {
        return status;
    }

    /** The reason for a unit that failed with {@code sqlState}; empty when the failure is unexpected. */
    static Optional<HaltReason> ofSqlState(String sqlState) {
        return Arrays.stream(values()).filter(reason -> sqlState.equals(reason.sqlState)).findFirst();
    }
}
