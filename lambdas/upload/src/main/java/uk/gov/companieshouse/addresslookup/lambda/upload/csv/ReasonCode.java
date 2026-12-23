package uk.gov.companieshouse.addresslookup.lambda.upload.csv;

/**
 * Why an Upload invocation stopped and needs operator attention. The constant name is the wire
 * value logged as {@code reason_code}; every reason maps to the NEEDS_ATTENTION status. In the
 * style of db-operation's HaltReason.
 */
public enum ReasonCode {
    /** More collapsed rows than UPLOAD_MAX_ROWS allows in memory. */
    COU_TOO_LARGE,
    /** A dataset's validFromDate does not continue the last applied release. */
    COU_CONTINUITY_GAP,
    /** No FULL release has been applied yet, so there is nothing to continue from. */
    NO_FULL_LOADED,
    /** An active table is missing its primary key, so upserts cannot conflict on it. */
    ACTIVE_KEYS_MISSING,
    /** The CSV header or schemaVersion does not match the pinned catalog. */
    SCHEMA_UNSUPPORTED,
    /** The COU itself is invalid: bad keys, dates, changetypes, duplicates or column values. */
    INVALID_COU
}
