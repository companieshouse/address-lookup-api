package uk.gov.companieshouse.addresslookup.lambda.download.service;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.getExceptionText;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.sanitizeUrl;

import java.io.IOException;
import java.io.InputStream;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.download.NeedsAttentionException;
import uk.gov.companieshouse.addresslookup.lambda.download.RunFailure;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.PermanentFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.TransientFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsClient;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsHttpStatusException;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.StreamingS3;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;
import uk.gov.companieshouse.release.model.Dataset;

/**
 * Downloads one listed file to Landing when it is not already there. The file is streamed with a
 * multipart upload, which is completed only if the size and MD5 match. A size or MD5 mismatch is
 * retried once; a 429, a 5xx or an I/O error is retried once after a wait.
 */
final class FileDownloader {
    private static final Logger LOG = LoggerFactory.getLogger(FileDownloader.class.getName());
    private static final String LOG_DATASET = "dataset";
    private static final String LOG_RELEASE_ID = "release_id";
    private static final String LOG_FILE_NAME = "file_name";
    private static final String LOG_S3_KEY = "s3_key";

    private static final String ZIP_FILE_UPLOAD_ERROR_MESSAGE =
            "Error occurred whilst attempting to verify if the ZIP file has previously been stored"
                    + " in the S3 bucket.";
    private static final String REASON_CODE_ZIP_FILE_UPLOAD_FAILURE = "ZIP_FILE_UPLOAD_FAILURE";

    private static final int MAX_INTEGRITY_ATTEMPTS = 2;

    // A 429, a 5xx or an I/O error is retried once in the same run, after this wait.
    static final Duration TRANSIENT_RETRY_WAIT = Duration.ofSeconds(5);

    // terraform/groups/s3 expires Landing objects with this tag after landing_retention_days.
    static final String RETENTION_TAGGING = "retention=download";

    // Tests replace the wait, so they do not really sleep.
    @FunctionalInterface
    interface RetryWait {
        void pause(Duration waitDuration) throws InterruptedException;
    }

    private final S3Client s3;
    private final OsClient os;
    private final long maxZipBytes;
    private final RetryWait retryWait;

    FileDownloader(S3Client s3, OsClient os, long maxZipBytes, RetryWait retryWait) {
        this.s3 = s3;
        this.os = os;
        this.maxZipBytes = maxZipBytes;
        this.retryWait = retryWait;
    }

    void downloadIfMissing(
            ListedFile file, String manifestReleaseId, String landingBucket, RunTimeGuard timeGuard)
            throws PermanentFailureException,
            TransientFailureException,
            NeedsAttentionException,
            TimeGuardStop {
        if (isPresent(landingBucket, file)) {
            LOG.info("Download already present", Map.of(LOG_S3_KEY, file.s3Key()));
            return;
        }
        timeGuard.checkBeforeStart(file, Duration.ZERO);

        String sanitizedDatasetUrl = sanitizeUrl(file.url());
        LOG.info(
                "Download started",
                Map.of(
                        LOG_RELEASE_ID,
                        Objects.toString(manifestReleaseId),
                        LOG_DATASET,
                        Objects.toString(file.dataset()),
                        LOG_FILE_NAME,
                        file.fileName(),
                        "source_url",
                        sanitizedDatasetUrl));

        // StreamingS3 validates the size and MD5 before completing the multipart upload.
        long startRemainingMillis = timeGuard.remainingMillis();
        StreamingS3.Uploaded upload = upload(file, timeGuard, landingBucket, manifestReleaseId);
        timeGuard.recordDownload(
                upload.bytes(), startRemainingMillis - timeGuard.remainingMillis());

        LOG.info(
                "Download completed",
                Map.of(
                        LOG_RELEASE_ID,
                        Objects.toString(manifestReleaseId),
                        LOG_DATASET,
                        Objects.toString(file.dataset()),
                        LOG_S3_KEY,
                        Objects.toString(upload.key())));
    }

    // A file is present when it exists with the expected size and x-amz-meta-md5.
    private boolean isPresent(String landingBucket, ListedFile file) {
        HeadObjectResponse head;
        try {
            head =
                    s3.headObject(
                            HeadObjectRequest.builder()
                                    .bucket(landingBucket)
                                    .key(file.s3Key())
                                    .build());
        } catch (S3Exception headFailure) {
            if (headFailure.statusCode() == 404) {
                return false;
            }
            throw headFailure;
        }
        return file.md5().equalsIgnoreCase(head.metadata().get(StreamingS3.MD5_METADATA_KEY))
                && (file.sizeBytes() == null || file.sizeBytes().equals(head.contentLength()));
    }

    private StreamingS3.Uploaded upload(
            ListedFile file, RunTimeGuard timeGuard, String landingBucket, String manifestReleaseId)
            throws TransientFailureException,
            PermanentFailureException,
            NeedsAttentionException,
            TimeGuardStop {

        String dataset = file.dataset();
        String uploadS3Key = file.s3Key();
        Exception lastIntegrityMismatch = null;
        int integrityAttempts = 0;
        boolean transientFailureRetried = false;
        boolean waitBeforeDownload = false;
        // A size or MD5 mismatch is retried once in the same run, with no wait. A 429, a 5xx or
        // an I/O error is retried once in the same run, after TRANSIENT_RETRY_WAIT.
        while (integrityAttempts < MAX_INTEGRITY_ATTEMPTS) {
            try (var inputStream = openDownload(file.url(), waitBeforeDownload)) {
                return new StreamingS3(s3, timeGuard::remainingMillis)
                        .putOverwrite(
                                inputStream,
                                landingBucket,
                                uploadS3Key,
                                file.md5(),
                                file.sizeBytes(),
                                maxZipBytes,
                                RETENTION_TAGGING);
            } catch (StreamingS3.ChecksumMismatchException | StreamingS3.SizeMismatchException e) {
                lastIntegrityMismatch = e;
                integrityAttempts++;
                waitBeforeDownload = false;
                LOG.info(
                        "Integrity mismatch on download attempt",
                        Map.of(
                                LOG_DATASET, dataset,
                                "attempt", integrityAttempts,
                                LOG_S3_KEY, uploadS3Key));
            } catch (OsHttpStatusException | IOException failure) {
                checkTransientRetryAllowed(failure, transientFailureRetried, file, manifestReleaseId);
                timeGuard.checkBeforeStart(file, TRANSIENT_RETRY_WAIT);
                transientFailureRetried = true;
                waitBeforeDownload = true;
                logTransientRetry(dataset, uploadS3Key);
            } catch (StreamingS3.ExistingObjectVerificationException exception) {
                throw existingObjectVerificationFailure(exception, dataset, manifestReleaseId);
            } catch (NoSuchAlgorithmException exception) {
                throw PermanentFailureException.builder()
                        .description(exception.getMessage())
                        .cause(exception)
                        .dataset(Dataset.named(dataset))
                        .reasonCode("UNRECOGNISED_DIGEST_SCHEME")
                        .releaseId(manifestReleaseId)
                        .build();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw transientUploadFailure(exception, file, manifestReleaseId);
            }
        }
        String reasonCode =
                lastIntegrityMismatch instanceof StreamingS3.SizeMismatchException
                        ? NeedsAttentionException.SIZE_MISMATCH
                        : NeedsAttentionException.CHECKSUM_MISMATCH;
        throw new NeedsAttentionException(
                reasonCode,
                file.fileName(),
                "Download integrity check failed after retry: "
                        + getExceptionText(lastIntegrityMismatch)
                        + " s3Key="
                        + uploadS3Key,
                lastIntegrityMismatch);
    }

    private static void checkTransientRetryAllowed(
            Exception failure,
            boolean transientFailureRetried,
            ListedFile file,
            String manifestReleaseId)
            throws TransientFailureException, NeedsAttentionException {
        if (failure instanceof OsHttpStatusException osFailure) {
            NeedsAttentionException needsAttention =
                    NeedsAttentionException.fromOsStatus(osFailure, file.fileName());
            if (needsAttention != null) {
                throw needsAttention;
            }
            if (transientFailureRetried || !RunFailure.isRetryableStatus(osFailure.statusCode())) {
                throw osFailure;
            }
        } else if (failure instanceof IOException ioFailure
                && (transientFailureRetried || isRunStopping(ioFailure))) {
            throw transientUploadFailure(ioFailure, file, manifestReleaseId);
        }
    }

    private static TransientFailureException transientUploadFailure(
            Exception failure, ListedFile file, String manifestReleaseId) {
        return TransientFailureException.builder()
                .description(failure.getMessage())
                .cause(failure)
                .dataset(Dataset.named(file.dataset()))
                .reasonCode(REASON_CODE_ZIP_FILE_UPLOAD_FAILURE)
                .releaseId(manifestReleaseId)
                .build();
    }

    // The wait is inside the download call, so an interrupt during the wait is handled like an
    // interrupt during the download.
    private InputStream openDownload(String url, boolean waitBeforeDownload)
            throws IOException, InterruptedException {
        if (waitBeforeDownload) {
            retryWait.pause(TRANSIENT_RETRY_WAIT);
        }
        return os.download(url);
    }

    private static void logTransientRetry(String dataset, String s3Key) {
        LOG.info(
                "Transient failure on download attempt, retrying after a wait",
                Map.of(
                        LOG_DATASET, dataset,
                        LOG_S3_KEY, s3Key,
                        "wait_millis", TRANSIENT_RETRY_WAIT.toMillis()));
    }

    // The run is out of time or is being stopped, so a retry cannot finish in this run.
    private static boolean isRunStopping(IOException failure) {
        return failure instanceof StreamingS3.DeadlineApproachingException
                || failure.getCause() instanceof TimeoutException
                || Thread.currentThread().isInterrupted();
    }

    private static PermanentFailureException existingObjectVerificationFailure(
            StreamingS3.ExistingObjectVerificationException exception,
            String dataset,
            String releaseId)
            throws TransientFailureException {

        if (isExistingObjectVerificationExceptionTransient(exception)) {
            throw TransientFailureException.builder()
                    .description(ZIP_FILE_UPLOAD_ERROR_MESSAGE)
                    .cause(exception.getCause())
                    .dataset(Dataset.named(dataset))
                    .reasonCode(REASON_CODE_ZIP_FILE_UPLOAD_FAILURE)
                    .releaseId(releaseId)
                    .build();
        }
        return PermanentFailureException.builder()
                .description(ZIP_FILE_UPLOAD_ERROR_MESSAGE)
                .dataset(Dataset.named(dataset))
                .cause(exception.getCause())
                .reasonCode(REASON_CODE_ZIP_FILE_UPLOAD_FAILURE)
                .releaseId(releaseId)
                .build();
    }

    private static boolean isExistingObjectVerificationExceptionTransient(
            StreamingS3.ExistingObjectVerificationException exception) {
        return switch (exception.getCause()) {
            case IOException _ -> true;
            case S3Exception s3e -> isStatusRetryable(s3e);
            default -> false;
        };
    }

    private static boolean isStatusRetryable(S3Exception s3Exception) {
        if (s3Exception.statusCode() >= 500)
            return true;
        if (s3Exception.statusCode() == 429)
            return true;
        return s3Exception.getCause() instanceof IOException;
    }
}
