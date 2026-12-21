package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

/**
 * Part sizes and parallelism of multipart uploads. The sequential path uses {@code partSizeBytes};
 * the pipelined path uses the smaller of that and {@code parallelPartSizeBytes}, with
 * {@code parallelUploads} upload threads.
 */
record UploadSettings(int partSizeBytes, int parallelPartSizeBytes, int parallelUploads) {
    private static final String PART_SIZE_ENV = "UPLOAD_PART_SIZE_MB";
    private static final String PARALLELISM_ENV = "UPLOAD_PARALLELISM";
    // Extra buffers let the reader keep reading while the oldest part's upload or digest finishes.
    static final int IN_FLIGHT_PER_UPLOAD = 2;
    private static final int DEFAULT_PART_SIZE_BYTES = 256 * 1024 * 1024;
    private static final int DEFAULT_PARALLEL_PART_SIZE_MB = 32;
    private static final int DEFAULT_PARALLEL_UPLOADS = 8;
    private static final int MB = 1024 * 1024;

    /** Reads UPLOAD_PART_SIZE_MB and UPLOAD_PARALLELISM, and rejects a buffer pool over half the heap. */
    static UploadSettings fromEnvironment() {
        var settings =
                new UploadSettings(
                        DEFAULT_PART_SIZE_BYTES,
                        boundedEnv(PART_SIZE_ENV, DEFAULT_PARALLEL_PART_SIZE_MB, 8, 256) * MB,
                        boundedEnv(PARALLELISM_ENV, DEFAULT_PARALLEL_UPLOADS, 1, 16));
        checkBufferBudget(
                settings.parallelPartSizeBytes(), settings.parallelUploads(), Runtime.getRuntime().maxMemory());
        return settings;
    }

    /** The default pipeline with a custom sequential part size (tests use tiny parts). */
    static UploadSettings withPartSize(int partSizeBytes) {
        return new UploadSettings(partSizeBytes, DEFAULT_PARALLEL_PART_SIZE_MB * MB, DEFAULT_PARALLEL_UPLOADS);
    }

    int pipelinedPartSizeBytes() {
        return Math.min(partSizeBytes, parallelPartSizeBytes);
    }

    static void checkBufferBudget(long partSizeBytes, int uploads, long maxHeapBytes) {
        long pooled = partSizeBytes * uploads * IN_FLIGHT_PER_UPLOAD;
        check(
                pooled <= maxHeapBytes / 2,
                PART_SIZE_ENV + " x " + PARALLELISM_ENV + " needs " + (pooled >> 20)
                        + " MB of buffers, over half of the " + (maxHeapBytes >> 20) + " MB heap");
    }

    private static int boundedEnv(String name, int fallback, int min, int max) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank())
            return fallback;
        int value;
        try {
            value = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be an integer", e);
        }
        check(value >= min && value <= max, name + " must be between " + min + " and " + max);
        return value;
    }
}
