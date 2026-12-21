package uk.gov.companieshouse.addresslookup.lambda.download.discovery;

public record VersionCursor(
        String dataPackageId, String lastProcessedVersionId, String lastProcessedDate) {}
