package uk.gov.companieshouse.addresslookup.lambda.download.transfer;

import com.amazonaws.services.lambda.runtime.Context;
import java.time.Duration;

/**
 * The time guard of one run. Before each file except the first file started in the run, the time
 * left must be more than size / throughput + MARGIN. The start throughput is used until a file is
 * downloaded in the run. Then the measured rate of the run is used.
 *
 * <p>The first file started in the run, and its in-run retry, has no check, so
 * add_gb_builtaddress.zip can always begin. At the start throughput it needs more than a
 * 15-minute run. A hard timeout is finished by the next run.
 */
final class RunTimeGuard {
    static final long START_THROUGHPUT_BYTES_PER_SECOND = 10_000_000L;
    // 30 s for StreamingS3 to stop and abort, plus 30 s to complete the upload, write the
    // manifest and return the result.
    static final Duration MARGIN = Duration.ofSeconds(60);

    private final Context context;
    private String firstFileS3Key;
    private long downloadedBytes;
    private long downloadMillis;

    RunTimeGuard(Context context) {
        this.context = context;
    }

    long remainingMillis() {
        return context.getRemainingTimeInMillis();
    }

    /** Stops the run when the wait and the file cannot finish in the time left. */
    void checkBeforeStart(ListedFile file, Duration waitBeforeStart) throws TimeGuardStop {
        if (firstFileS3Key == null) {
            firstFileS3Key = file.s3Key();
        }
        if (firstFileS3Key.equals(file.s3Key())) {
            return;
        }
        long requiredMillis =
                waitBeforeStart.toMillis()
                        + estimatedDownloadMillis(file.sizeBytes())
                        + MARGIN.toMillis();
        long remainingMillis = remainingMillis();
        if (remainingMillis <= requiredMillis) {
            throw new TimeGuardStop(remainingMillis, requiredMillis);
        }
    }

    void recordDownload(long bytes, long elapsedMillis) {
        downloadedBytes += bytes;
        downloadMillis += Math.max(0, elapsedMillis);
    }

    // The measured rate is all bytes downloaded in this run / all download time in this run.
    // A historical manifest ZIP has no size, so only the margin is used for it.
    private long estimatedDownloadMillis(Long sizeBytes) {
        if (sizeBytes == null) {
            return 0;
        }
        if (downloadedBytes == 0) {
            return sizeBytes * 1000 / START_THROUGHPUT_BYTES_PER_SECOND;
        }
        return sizeBytes * downloadMillis / downloadedBytes;
    }
}
