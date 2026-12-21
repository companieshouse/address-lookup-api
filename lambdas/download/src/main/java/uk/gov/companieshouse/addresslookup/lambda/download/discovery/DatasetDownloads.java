package uk.gov.companieshouse.addresslookup.lambda.download.discovery;

import uk.gov.companieshouse.release.model.Download;

/** The two listed files of one dataset in a version: its ZIP and its order summary. */
record DatasetDownloads(Download zip, Download orderSummary) {}
