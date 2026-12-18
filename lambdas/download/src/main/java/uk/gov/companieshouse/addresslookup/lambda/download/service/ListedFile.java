package uk.gov.companieshouse.addresslookup.lambda.download.service;

/**
 * One listed file of the version: a ZIP or an order summary. sizeBytes is null only for a
 * historical manifest ZIP.
 */
record ListedFile(
        String dataset, String fileName, String url, String md5, Long sizeBytes, String s3Key) {}
