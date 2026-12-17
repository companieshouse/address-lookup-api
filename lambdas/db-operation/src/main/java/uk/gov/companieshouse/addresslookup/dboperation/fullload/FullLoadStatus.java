package uk.gov.companieshouse.addresslookup.dboperation.fullload;

/** The status of a FULL load response. The constant name is the wire value. */
public enum FullLoadStatus {
    /** Every unit ran; the release is complete. */
    COMPLETE,

    /** More units remain; the Supply Pipeline re-invokes. */
    IN_PROGRESS,

    /** A human must look before the next invocation can make progress. */
    NEEDS_ATTENTION
}
