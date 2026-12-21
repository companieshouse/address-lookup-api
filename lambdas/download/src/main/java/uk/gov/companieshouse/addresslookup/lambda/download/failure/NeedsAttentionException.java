package uk.gov.companieshouse.addresslookup.lambda.download.failure;

import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsHttpStatusException;

/**
 * A failure that a person must look at. The run returns NEEDS_ATTENTION instead of failing. The
 * file is downloaded again on every later run. It is checked, because the Handler and
 * DownloadService must always turn it into a NEEDS_ATTENTION result.
 */
public final class NeedsAttentionException extends Exception {
    public static final String OS_ACCESS_DENIED = "OS_ACCESS_DENIED";
    public static final String OS_FILE_NOT_FOUND = "OS_FILE_NOT_FOUND";
    public static final String UNSUPPORTED_SCHEMA_VERSION = "UNSUPPORTED_SCHEMA_VERSION";
    public static final String CHECKSUM_MISMATCH = "CHECKSUM_MISMATCH";
    public static final String SIZE_MISMATCH = "SIZE_MISMATCH";
    public static final String DATASET_MISSING = "DATASET_MISSING";
    public static final String FEED_MISMATCH = "FEED_MISMATCH";

    private final String reasonCode;
    private final String fileName;

    public NeedsAttentionException(
            String reasonCode, String fileName, String description, Throwable cause) {
        super(reasonCode + ": " + description, cause);
        this.reasonCode = reasonCode;
        this.fileName = fileName;
    }

    /**
     * Returns a NeedsAttentionException for a 401 or 403, or for a 404 on a listed file. Returns
     * null for any other failure.
     */
    public static NeedsAttentionException fromOsStatus(Exception failure, String listedFileName) {
        if (!(failure instanceof OsHttpStatusException osStatusFailure)) {
            return null;
        }
        int statusCode = osStatusFailure.statusCode();
        if (statusCode == 401 || statusCode == 403) {
            return new NeedsAttentionException(
                    OS_ACCESS_DENIED, listedFileName, failure.getMessage(), failure);
        }
        if (statusCode == 404 && listedFileName != null) {
            return new NeedsAttentionException(
                    OS_FILE_NOT_FOUND, listedFileName, failure.getMessage(), failure);
        }
        return null;
    }

    public String reasonCode() {
        return reasonCode;
    }

    public String fileName() {
        return fileName;
    }
}
