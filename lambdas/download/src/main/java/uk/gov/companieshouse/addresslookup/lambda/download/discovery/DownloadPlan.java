package uk.gov.companieshouse.addresslookup.lambda.download.discovery;

import java.util.Map;
import uk.gov.companieshouse.release.model.Download;
import uk.gov.companieshouse.release.model.ReleaseManifest;

/**
 * The version plan, built in memory on every run. The manifest lists the ZIPs. The order summary
 * files (name, URL, size and MD5 from the version response) are kept by dataset name, so the
 * manifest does not change.
 */
public record DownloadPlan(ReleaseManifest manifest, Map<String, Download> orderSummaryDownloads) {}
