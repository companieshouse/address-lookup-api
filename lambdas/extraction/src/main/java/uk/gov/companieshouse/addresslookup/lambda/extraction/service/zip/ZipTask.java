package uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip;

/** A ZIP object in Landing to unpack into the output prefix. */
public record ZipTask(
        String sourceKey, String sourceVersion, String dataset, String outputPrefix, String bucket) {}
