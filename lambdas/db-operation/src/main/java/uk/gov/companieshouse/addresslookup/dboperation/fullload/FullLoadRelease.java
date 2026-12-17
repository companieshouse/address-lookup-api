package uk.gov.companieshouse.addresslookup.dboperation.fullload;

/**
 * A FULL release as the database knows it: the identifiers a response reports, and the target date
 * (the FULL's productVersion) that the COU start pipeline logs for its approval step.
 */
public record FullLoadRelease(String releaseId, String dataPackage, String versionId, String target) {}
