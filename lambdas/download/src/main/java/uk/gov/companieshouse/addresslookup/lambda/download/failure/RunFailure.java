package uk.gov.companieshouse.addresslookup.lambda.download.failure;

import java.io.IOException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse.Status;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.AbstractLambdaFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.TransientFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsHttpStatusException;

/**
 * The status and reason code that a failure gives to the run. The Lambda never fails because of
 * them. A failure that may pass on its own gives IN_PROGRESS, so the Supply Pipeline runs again.
 * Any other failure gives NEEDS_ATTENTION.
 */
public record RunFailure(Status status, String reasonCode) {
    public static final String TRANSIENT_FAILURE = "TRANSIENT_FAILURE";
    public static final String PERMANENT_FAILURE = "PERMANENT_FAILURE";

    public static RunFailure from(Exception failure) {
        if (failure instanceof NeedsAttentionException needsAttention) {
            return new RunFailure(Status.NEEDS_ATTENTION, needsAttention.reasonCode());
        }
        boolean isTransient = isTransient(failure);
        String defaultReasonCode = isTransient ? TRANSIENT_FAILURE : PERMANENT_FAILURE;
        String reasonCode =
                failure instanceof AbstractLambdaFailureException lambdaFailure
                        && lambdaFailure.reasonCode() != null
                                ? lambdaFailure.reasonCode()
                                : defaultReasonCode;
        return new RunFailure(isTransient ? Status.IN_PROGRESS : Status.NEEDS_ATTENTION, reasonCode);
    }

    /** Returns the status that needs more action. NEEDS_ATTENTION wins over IN_PROGRESS. */
    public static Status moreUrgent(Status currentStatus, Status newStatus) {
        if (currentStatus == Status.NEEDS_ATTENTION || newStatus == Status.NEEDS_ATTENTION) {
            return Status.NEEDS_ATTENTION;
        }
        return newStatus;
    }

    private static boolean isTransient(Exception failure) {
        return switch (failure) {
            case TransientFailureException _ -> true;
            case OsHttpStatusException osStatusFailure -> isRetryableStatus(osStatusFailure.statusCode());
            case S3Exception s3Failure -> isRetryableStatus(s3Failure.statusCode());
            case SdkClientException _ -> true;
            case IOException _ -> true;
            default -> false;
        };
    }

    /** A 429 or a 5xx may pass on its own. */
    public static boolean isRetryableStatus(int statusCode) {
        return statusCode == 429 || statusCode >= 500;
    }
}
