package uk.gov.companieshouse.addresslookup.lambda.download.transfer;

import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;

/** What every file download of one run shares: the release, where files land, and the time guard. */
record DownloadRun(
        String releaseId,
        KeyLayout.PackageVersion packageVersion,
        String landingBucket,
        RunTimeGuard timeGuard) {}
