package uk.gov.companieshouse.addresslookup.lambda.download.model;

import uk.gov.companieshouse.release.model.SupplyType;
import java.util.List;

/**
 * The result of one run (ALS-147). feed is the function's FEED. reason is set only for
 * NEEDS_ATTENTION. filesDone and filesRemaining count files (a ZIP and an order summary for each
 * dataset). failed lists every file that is not done.
 */
public record DownloadResponse(
        Status status,
        SupplyType mode,
        String feed,
        String reason,
        Version version,
        int filesDone,
        int filesRemaining,
        List<FailedFile> failed) {
    public enum Status {
        IN_PROGRESS, COMPLETE, NOTHING_NEW, NEEDS_ATTENTION;
    }

    // The component names are the JSON field names. The Lambda runtime does not read Jackson
    // annotations.
    public record Version(String data_package, String version_id) {}

    public record FailedFile(String file, boolean needsAttention, String lastError) {}
}
