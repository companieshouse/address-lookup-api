package uk.gov.companieshouse.addresslookup.lambda.upload;

import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;

/**
 * What one Upload invocation ended as. APPLIED and NOTHING_TO_DO are healthy; WAITING means a later
 * run should retry (nothing landed yet, or the release is not ready); NEEDS_ATTENTION carries the
 * reason code the metric filter alarms on. {@code peakHeapMb} is the invocation's peak JVM heap, added by
 * the handler for every outcome (0 until then).
 */
public record UploadResult(
        Status status,
        int applied,
        ReasonCode reason,
        String dataset,
        String detail,
        long durationMs,
        long peakHeapMb) {

    /** This result with the invocation's peak heap recorded. */
    public UploadResult withPeakHeapMb(long peakHeapMb) {
        return new UploadResult(status, applied, reason, dataset, detail, durationMs, peakHeapMb);
    }

    public enum Status {
        APPLIED,
        WAITING,
        NEEDS_ATTENTION,
        NOTHING_TO_DO
    }

    /** @param applied releases already applied by this invocation before it had to wait */
    public static UploadResult waiting(int applied, String detail, long durationMs) {
        return new UploadResult(Status.WAITING, applied, null, null, detail, durationMs, 0);
    }

    public static UploadResult applied(int count, long durationMs) {
        return new UploadResult(Status.APPLIED, count, null, null, null, durationMs, 0);
    }

    public static UploadResult nothingToDo(long durationMs) {
        return new UploadResult(Status.NOTHING_TO_DO, 0, null, null, null, durationMs, 0);
    }

    /** @param applied releases already committed earlier in the same invocation */
    public static UploadResult needsAttention(
            int applied, ReasonCode reason, String dataset, String detail, long durationMs) {
        return new UploadResult(Status.NEEDS_ATTENTION, applied, reason, dataset, detail, durationMs, 0);
    }
}
