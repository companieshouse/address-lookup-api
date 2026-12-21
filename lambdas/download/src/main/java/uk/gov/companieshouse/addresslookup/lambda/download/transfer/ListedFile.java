package uk.gov.companieshouse.addresslookup.lambda.download.transfer;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.required;

import com.fasterxml.jackson.databind.JsonNode;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.Download;

/**
 * One listed file of the version: a ZIP or an order summary. sizeBytes is null only for a
 * historical manifest ZIP.
 */
record ListedFile(
        String dataset, String fileName, String url, String md5, Long sizeBytes, String s3Key) {
    static final String ORDER_SUMMARY_SUFFIX = "_orderSummary.json";
    private static final String MD5_PATTERN = "(?i)[0-9a-f]{32}";

    static String zipFileName(String dataset) {
        return dataset + ".zip";
    }

    static String orderSummaryFileName(String dataset) {
        return dataset + ORDER_SUMMARY_SUFFIX;
    }

    /** The ZIP of {@code dataset}, as listed in the release manifest. */
    static ListedFile zip(String dataset, JsonNode manifest, KeyLayout.PackageVersion packageVersion) {
        JsonNode datasetNode = manifest.path(dataset);
        check(datasetNode.isObject(), "Missing dataset in acquisition plan");

        JsonNode zipNode = datasetNode.path("zip");
        String fileName = required(zipNode, "fileName");
        check(zipFileName(dataset).equals(fileName), "Unexpected ZIP filename");
        String md5 = required(zipNode, "md5");
        check(md5.matches(MD5_PATTERN), "Invalid ZIP MD5");
        Long sizeBytes = optionalSize(zipNode.path("size"));
        String url = required(zipNode, "url");

        return new ListedFile(
                dataset, fileName, url, md5, sizeBytes, KeyLayout.downloadZipKey(packageVersion, Dataset.named(dataset)));
    }

    /** The order summary of {@code dataset}, as listed in the version response. */
    static ListedFile orderSummary(String dataset, Download download, KeyLayout.PackageVersion packageVersion) {
        check(download != null, "Missing order summary in download plan");
        String fileName = orderSummaryFileName(dataset);
        check(fileName.equals(download.fileName()), "Unexpected order summary filename");
        check(download.md5() != null && download.md5().matches(MD5_PATTERN), "Invalid order summary MD5");
        check(download.size() > 0, "INVALID_ORDER_SUMMARY_SIZE: expected a positive byte count");
        check(download.url() != null, "Missing order summary URL");

        return new ListedFile(
                dataset,
                fileName,
                download.url(),
                download.md5(),
                download.size(),
                KeyLayout.orderSummaryKey(packageVersion, Dataset.named(dataset)));
    }

    // Historical manifests do not contain a size. Supplied sizes must be valid.
    private static Long optionalSize(JsonNode sizeNode) {
        if (sizeNode.isMissingNode()) {
            return null;
        }
        check(
                sizeNode.isIntegralNumber() && sizeNode.canConvertToLong() && sizeNode.longValue() > 0,
                "INVALID_ZIP_SIZE: expected a positive byte count");
        return sizeNode.longValue();
    }
}
