package uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint;

/** Checkpointed outcome of one ZIP member. */
public record Member(String action, long bytes, String outputKey, String versionId, String sha256) {}
