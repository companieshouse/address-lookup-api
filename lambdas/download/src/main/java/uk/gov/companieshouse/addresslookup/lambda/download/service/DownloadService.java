package uk.gov.companieshouse.addresslookup.lambda.download.service;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.getExceptionText;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.required;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.sanitizeUrl;

import com.amazonaws.services.lambda.runtime.Context;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.download.NeedsAttentionException;
import uk.gov.companieshouse.addresslookup.lambda.download.RunFailure;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadPlan;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.AcquisitionProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.PermanentFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.TransientFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsClient;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsHttpStatusException;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.ReleaseStore;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.StreamingS3;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.DatasetDefault;
import uk.gov.companieshouse.release.model.Download;
import uk.gov.companieshouse.release.model.ReleaseManifest;
import uk.gov.companieshouse.release.model.SupplyType;

@Component
public final class DownloadService {
    private static final Logger LOG = LoggerFactory.getLogger(DownloadService.class.getName());
    private static final String DOWNLOAD_COMMAND_DATASET = "dataset";
    private static final String ORDER_SUMMARY_SUFFIX = "_orderSummary.json";
    private static final String LOG_RELEASE_ID = "release_id";
    private static final String LOG_FILE_NAME = "file_name";
    private static final String LOG_S3_KEY = "s3_key";
    static final String DOWNLOAD_FILE_FAILED_MESSAGE = "Download file failed";
    // Result reason for a failure tied to one file download. The log keeps the specific code.
    static final String DOWNLOAD_FAILED = "DOWNLOAD_FAILED";
    // A ZIP and an order summary.
    private static final int FILES_PER_DATASET = 2;

    private static final String ZIP_FILE_UPLOAD_ERROR_MESSAGE =
            "Error occurred whilst attempting to verify if the ZIP file has previously been stored"
                    + " in the S3 bucket.";

    private static final String REASON_CODE_ZIP_FILE_UPLOAD_FAILURE = "ZIP_FILE_UPLOAD_FAILURE";

    private static final int MAX_INTEGRITY_ATTEMPTS = 2;

    // A 429, a 5xx or an I/O error is retried once in the same run, after this wait.
    static final Duration TRANSIENT_RETRY_WAIT = Duration.ofSeconds(5);

    // Time guard. Before each file except the first file started in the run, the time left must
    // be more than size / throughput + TIME_GUARD_MARGIN. The start throughput is used until a
    // file is downloaded in the run. Then the measured rate of the run is used.
    private static final long START_THROUGHPUT_BYTES_PER_SECOND = 10_000_000L;
    // 30 s for StreamingS3 to stop and abort, plus 30 s to complete the upload, write the
    // manifest and return the result.
    private static final Duration TIME_GUARD_MARGIN = Duration.ofSeconds(60);
    static final String TIME_GUARD_LAST_ERROR = "Time guard: not enough time left";

    // The largest file (about 10 GB). It is downloaded first, so it begins at the start of a run.
    private static final String FIRST_DATASET = "add_gb_builtaddress";

    // terraform/groups/s3 expires Landing objects with this tag after landing_retention_days.
    static final String RETENTION_TAGGING = "retention=download";

    private final S3Client s3;
    private final OsClient os;
    private final AcquisitionProperties properties;
    private final RetryWait retryWait;

    private final ReleaseStore store;

    // One listed file of the version: a ZIP or an order summary. sizeBytes is null only for a
    // historical manifest ZIP.
    private record ListedFile(
            String dataset, String fileName, String url, String md5, Long sizeBytes, String s3Key) {}

    // Tests replace the wait, so they do not really sleep.
    @FunctionalInterface
    interface RetryWait {
        void pause(Duration waitDuration) throws InterruptedException;
    }

    @Autowired
    public DownloadService(S3Client s3, OsClient os, AcquisitionProperties properties) {
        this(s3, os, properties, Thread::sleep);
    }

    DownloadService(
            S3Client s3, OsClient os, AcquisitionProperties properties, RetryWait retryWait) {
        this.s3 = s3;
        this.os = os;
        this.properties = properties;
        this.retryWait = retryWait;
        store = new ReleaseStore(s3);
        AcquisitionProperties.required(properties.landingBucket(), "LANDING_BUCKET");
    }

    public DownloadResponse download(DownloadPlan downloadPlan, Context context) {

        ReleaseManifest releaseManifest = validatePlan(downloadPlan);
        JsonNode manifestNode = manifestToJsonNode(releaseManifest);
        String manifestReleaseId = releaseManifest.id().toString();
        KeyLayout.PackageVersion packageVersion = derivePackageVersionFromManifest(releaseManifest);

        String landingBucket = properties.landingBucket();

        int filesDone = 0;
        List<DownloadResponse.FailedFile> failedFiles = new ArrayList<>();
        DownloadResponse.Status failureStatus = null;
        boolean runStopped = false;
        RunTimeGuard timeGuard = new RunTimeGuard(context);

        // One file at a time, in this order.
        for (DatasetDefault dataset : downloadOrder(properties.datasets())) {
            String zipFileName = dataset.name() + ".zip";
            String orderSummaryFileName = dataset.name() + ORDER_SUMMARY_SUFFIX;
            if (runStopped) {
                failedFiles.add(notStarted(zipFileName));
                failedFiles.add(notStarted(orderSummaryFileName));
                continue;
            }
            String currentFileName = zipFileName;
            try {
                processDataSet(dataset.name(), manifestReleaseId, packageVersion,
                        landingBucket, manifestNode, timeGuard);
                filesDone++;
                currentFileName = orderSummaryFileName;
                processOrderSummary(
                        dataset.name(),
                        downloadPlan.orderSummaryDownloads().get(dataset.name()),
                        manifestReleaseId,
                        packageVersion,
                        landingBucket,
                        timeGuard);
                filesDone++;
            } catch (TimeGuardStop timeGuardStop) {
                // Not a failure. The run stops and the other files stay for the next run.
                LOG.info(
                        "Time guard stopped the run",
                        Map.of(
                                LOG_RELEASE_ID, manifestReleaseId,
                                DOWNLOAD_COMMAND_DATASET, dataset.name(),
                                LOG_FILE_NAME, currentFileName,
                                "remaining_millis", timeGuardStop.remainingMillis,
                                "required_millis", timeGuardStop.requiredMillis));
                failedFiles.add(
                        new DownloadResponse.FailedFile(
                                currentFileName, false, TIME_GUARD_LAST_ERROR));
                if (currentFileName.equals(zipFileName)) {
                    failedFiles.add(notStarted(orderSummaryFileName));
                }
                failureStatus =
                        RunFailure.moreUrgent(failureStatus, DownloadResponse.Status.IN_PROGRESS);
                runStopped = true;
            } catch (Exception failure) {
                // A failed file does not stop the run. It is downloaded again on the next run.
                RunFailure runFailure = RunFailure.from(failure);
                failedFiles.add(
                        reportFileFailure(
                                failure, runFailure, manifestReleaseId, dataset.name(), currentFileName));
                if (currentFileName.equals(zipFileName)) {
                    // The order summary of this dataset is downloaded after its ZIP.
                    failedFiles.add(notStarted(orderSummaryFileName));
                }
                failureStatus = RunFailure.moreUrgent(failureStatus, runFailure.status());
                // The run is being stopped. The other files stay for the next run.
                runStopped = Thread.currentThread().isInterrupted();
            }
        }

        int filesRemaining = properties.datasets().size() * FILES_PER_DATASET - filesDone;
        DownloadResponse.Status status = failureStatus;
        if (status == null) {
            // Every file is present, so write the manifest last. An existing manifest is never
            // replaced (ifNoneMatch). The result is COMPLETE even if nothing was downloaded.
            String manifestKey = KeyLayout.dataPackageManifestKey(packageVersion);
            store.immutable(landingBucket, manifestKey, manifestNode);
            LOG.info(
                    "Manifest in place",
                    Map.of(LOG_RELEASE_ID, manifestReleaseId, LOG_S3_KEY, manifestKey));
            status = DownloadResponse.Status.COMPLETE;
        }

        // Every failure here is tied to one file download (ALS-142 code in the log).
        String reason = status == DownloadResponse.Status.NEEDS_ATTENTION ? DOWNLOAD_FAILED : null;
        return new DownloadResponse(
                status,
                releaseManifest.type(),
                properties.feed(),
                reason,
                new DownloadResponse.Version(
                        releaseManifest.dataPackageId(), releaseManifest.versionId()),
                filesDone,
                filesRemaining,
                failedFiles);
    }

    private static DownloadResponse.FailedFile reportFileFailure(
            Exception failure,
            RunFailure runFailure,
            String manifestReleaseId,
            String dataset,
            String currentFileName) {
        String failedFileName =
                failure instanceof NeedsAttentionException needsAttention
                                && needsAttention.fileName() != null
                        ? needsAttention.fileName()
                        : currentFileName;
        LOG.error(
                DOWNLOAD_FILE_FAILED_MESSAGE,
                failure,
                Map.of(
                        "status", runFailure.status().name(),
                        "reason_code", runFailure.reasonCode(),
                        LOG_RELEASE_ID, manifestReleaseId,
                        DOWNLOAD_COMMAND_DATASET, dataset,
                        LOG_FILE_NAME, failedFileName));
        return new DownloadResponse.FailedFile(
                failedFileName,
                runFailure.status() == DownloadResponse.Status.NEEDS_ATTENTION,
                lastError(failure, runFailure));
    }

    private static DownloadResponse.FailedFile notStarted(String fileName) {
        return new DownloadResponse.FailedFile(fileName, false, "Not started");
    }

    // FIRST_DATASET first. The other datasets keep their configured order (the sort is stable).
    private static List<DatasetDefault> downloadOrder(List<DatasetDefault> datasets) {
        List<DatasetDefault> orderedDatasets = new ArrayList<>(datasets);
        orderedDatasets.sort(
                Comparator.comparing(
                        (DatasetDefault dataset) -> !FIRST_DATASET.equals(dataset.name())));
        return orderedDatasets;
    }

    // An OS HTTP status gives "HTTP <status>", for example "HTTP 404". Any other failure gives
    // its reason code.
    private static String lastError(Exception failure, RunFailure runFailure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof OsHttpStatusException osStatusFailure) {
                return "HTTP " + osStatusFailure.statusCode();
            }
        }
        return runFailure.reasonCode();
    }

    private void processDataSet(String dataset, String manifestReleaseId, KeyLayout.PackageVersion packageVersion,
                                String landingBucket, JsonNode manifest, RunTimeGuard timeGuard
                                ) throws PermanentFailureException, TransientFailureException {
        LOG.info(
                "Download command accepted",
                Map.of(
                        LOG_RELEASE_ID,
                        Objects.toString(manifestReleaseId),
                        DOWNLOAD_COMMAND_DATASET,
                        Objects.toString(dataset)));

        // Read only this dataset from the manifest.
        JsonNode datasetJsonObj = manifest.path(dataset);
        check(datasetJsonObj.isObject(), "Missing dataset in acquisition plan");

        var datasetZipJsonObj = datasetJsonObj.path("zip");
        String datasetFileName = required(datasetZipJsonObj, "fileName");
        check((dataset + ".zip").equals(datasetFileName), "Unexpected ZIP filename");

        String expectedDatasetMd5 = required(datasetZipJsonObj, "md5");
        check(expectedDatasetMd5.matches("(?i)[0-9a-f]{32}"), "Invalid ZIP MD5");

        JsonNode sizeNode = datasetZipJsonObj.path("size");
        Long expectedSizeBytes = null;
        // Historical manifests do not contain a size. Supplied sizes must be valid.
        if (!sizeNode.isMissingNode()) {
            check(sizeNode.isIntegralNumber() && sizeNode.canConvertToLong()
                            && sizeNode.longValue() > 0,
                    "INVALID_ZIP_SIZE: expected a positive byte count");
            expectedSizeBytes = sizeNode.longValue();
        }

        String datasetUrl = required(datasetZipJsonObj, "url");

        String zipUploadS3Path =
                KeyLayout.downloadZipKey(packageVersion, Dataset.named(dataset));
        downloadIfMissing(
                new ListedFile(
                        dataset,
                        datasetFileName,
                        datasetUrl,
                        expectedDatasetMd5,
                        expectedSizeBytes,
                        zipUploadS3Path),
                manifestReleaseId,
                landingBucket,
                timeGuard);
    }

    // The order summary is a file like the ZIP. Its name, URL, size and MD5 come from the
    // version response.
    private void processOrderSummary(
            String dataset,
            Download orderSummaryDownload,
            String manifestReleaseId,
            KeyLayout.PackageVersion packageVersion,
            String landingBucket,
            RunTimeGuard timeGuard)
            throws PermanentFailureException, TransientFailureException {
        check(orderSummaryDownload != null, "Missing order summary in download plan");
        String orderSummaryFileName = dataset + ORDER_SUMMARY_SUFFIX;
        check(
                orderSummaryFileName.equals(orderSummaryDownload.fileName()),
                "Unexpected order summary filename");
        check(
                orderSummaryDownload.md5() != null
                        && orderSummaryDownload.md5().matches("(?i)[0-9a-f]{32}"),
                "Invalid order summary MD5");
        check(
                orderSummaryDownload.size() > 0,
                "INVALID_ORDER_SUMMARY_SIZE: expected a positive byte count");
        check(orderSummaryDownload.url() != null, "Missing order summary URL");

        downloadIfMissing(
                new ListedFile(
                        dataset,
                        orderSummaryFileName,
                        orderSummaryDownload.url(),
                        orderSummaryDownload.md5(),
                        orderSummaryDownload.size(),
                        KeyLayout.orderSummaryKey(packageVersion, Dataset.named(dataset))),
                manifestReleaseId,
                landingBucket,
                timeGuard);
    }

    private void downloadIfMissing(
            ListedFile file, String manifestReleaseId, String landingBucket, RunTimeGuard timeGuard)
            throws PermanentFailureException, TransientFailureException {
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
                        DOWNLOAD_COMMAND_DATASET,
                        Objects.toString(file.dataset()),
                        LOG_FILE_NAME,
                        file.fileName(),
                        "source_url",
                        sanitizedDatasetUrl));

        // StreamingS3 validates the size and MD5 before completing the multipart upload.
        long startRemainingMillis = timeGuard.remainingMillis();
        StreamingS3.Uploaded upload =
                getUpload(file, timeGuard, landingBucket, manifestReleaseId);
        timeGuard.recordDownload(
                upload.bytes(), startRemainingMillis - timeGuard.remainingMillis());

        LOG.info(
                "Download completed",
                Map.of(
                        LOG_RELEASE_ID,
                        Objects.toString(manifestReleaseId),
                        DOWNLOAD_COMMAND_DATASET,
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

    private static ReleaseManifest validatePlan(DownloadPlan downloadPlan) {
        check(downloadPlan != null, "Missing download plan");
        check(downloadPlan.manifest() != null, "Missing manifest entry");
        return downloadPlan.manifest();
    }

    private StreamingS3.Uploaded getUpload(
            ListedFile file, RunTimeGuard timeGuard, String landingBucket, String manifestReleaseId)
            throws TransientFailureException, PermanentFailureException {

        String downloadCommandDataset = file.dataset();
        String datasetFileName = file.fileName();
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
                                properties.maxZipBytes(),
                                RETENTION_TAGGING);
            } catch (StreamingS3.ChecksumMismatchException | StreamingS3.SizeMismatchException e) {
                lastIntegrityMismatch = e;
                integrityAttempts++;
                waitBeforeDownload = false;
                LOG.info(
                        "Integrity mismatch on download attempt",
                        Map.of(
                                DOWNLOAD_COMMAND_DATASET, downloadCommandDataset,
                                "attempt", integrityAttempts,
                                LOG_S3_KEY, uploadS3Key));
            } catch (OsHttpStatusException | IOException failure) {
                checkTransientRetryAllowed(failure, transientFailureRetried, file, manifestReleaseId);
                timeGuard.checkBeforeStart(file, TRANSIENT_RETRY_WAIT);
                transientFailureRetried = true;
                waitBeforeDownload = true;
                logTransientRetry(downloadCommandDataset, uploadS3Key);
            } catch (StreamingS3.ExistingObjectVerificationException exception) {
                throw handleExistingObjectVerificationException(
                        exception, downloadCommandDataset, manifestReleaseId);
            } catch (NoSuchAlgorithmException exception) {
                throw PermanentFailureException.builder()
                        .description(exception.getMessage())
                        .cause(exception)
                        .dataset(Dataset.named(downloadCommandDataset))
                        .reasonCode("UNRECOGNISED_DIGEST_SCHEME")
                        .releaseId(manifestReleaseId)
                        .build();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw transientUploadFailure(exception, file, manifestReleaseId);
            }
        }
        String reasonCode = lastIntegrityMismatch instanceof StreamingS3.SizeMismatchException
                ? NeedsAttentionException.SIZE_MISMATCH : NeedsAttentionException.CHECKSUM_MISMATCH;
        throw new NeedsAttentionException(
                reasonCode,
                datasetFileName,
                "Download integrity check failed after retry: "
                        + getExceptionText(lastIntegrityMismatch)
                        + " s3Key="
                        + uploadS3Key,
                lastIntegrityMismatch);
    }

    private static void checkTransientRetryAllowed(
            Exception failure, boolean transientFailureRetried, ListedFile file, String manifestReleaseId)
            throws TransientFailureException {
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
                        DOWNLOAD_COMMAND_DATASET, dataset,
                        LOG_S3_KEY, s3Key,
                        "wait_millis", TRANSIENT_RETRY_WAIT.toMillis()));
    }

    // The run is out of time or is being stopped, so a retry cannot finish in this run.
    private static boolean isRunStopping(IOException failure) {
        return failure instanceof StreamingS3.DeadlineApproachingException
                || failure.getCause() instanceof TimeoutException
                || Thread.currentThread().isInterrupted();
    }

    // The time guard of one run. The first file started in the run, and its in-run retry, has no
    // check, so add_gb_builtaddress.zip can always begin. At the start throughput it needs more
    // than a 15-minute run. A hard timeout is finished by the next run.
    private static final class RunTimeGuard {
        private final Context context;
        private String firstFileS3Key;
        private long downloadedBytes;
        private long downloadMillis;

        private RunTimeGuard(Context context) {
            this.context = context;
        }

        private long remainingMillis() {
            return context.getRemainingTimeInMillis();
        }

        // Stops the run when the wait and the file cannot finish in the time left.
        private void checkBeforeStart(ListedFile file, Duration waitBeforeStart) {
            if (firstFileS3Key == null) {
                firstFileS3Key = file.s3Key();
            }
            if (firstFileS3Key.equals(file.s3Key())) {
                return;
            }
            long requiredMillis =
                    waitBeforeStart.toMillis()
                            + estimatedDownloadMillis(file.sizeBytes())
                            + TIME_GUARD_MARGIN.toMillis();
            long remainingMillis = remainingMillis();
            if (remainingMillis <= requiredMillis) {
                throw new TimeGuardStop(remainingMillis, requiredMillis);
            }
        }

        private void recordDownload(long bytes, long elapsedMillis) {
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

    // Not a failure. The file and the files after it are left for the next run.
    private static final class TimeGuardStop extends RuntimeException {
        private final long remainingMillis;
        private final long requiredMillis;

        private TimeGuardStop(long remainingMillis, long requiredMillis) {
            super(TIME_GUARD_LAST_ERROR, null, false, false);
            this.remainingMillis = remainingMillis;
            this.requiredMillis = requiredMillis;
        }
    }


    private PermanentFailureException handleExistingObjectVerificationException(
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
        } else {
            return PermanentFailureException.builder()
                    .description(ZIP_FILE_UPLOAD_ERROR_MESSAGE)
                    .dataset(Dataset.named(dataset))
                    .cause(exception.getCause())
                    .reasonCode(REASON_CODE_ZIP_FILE_UPLOAD_FAILURE)
                    .releaseId(releaseId)
                    .build();
        }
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
        if (s3Exception.statusCode() >= 500) return true;
        if (s3Exception.statusCode() == 429) return true;
        return s3Exception.getCause() instanceof IOException;
    }

    private static JsonNode manifestToJsonNode(ReleaseManifest manifest) {
        try {
            return manifest.json();
        } catch (IOException ex) {
            throw new IllegalArgumentException("Invalid manifest entry", ex);
        }
    }

    private KeyLayout.PackageVersion derivePackageVersionFromManifest(ReleaseManifest releaseManifest) {
        String versionId = releaseManifest.versionId();
        String packageId = releaseManifest.dataPackageId();
        SupplyType mode = releaseManifest.type();

        KeyLayout.Feed feed = switch(mode) {
            case SupplyType.COU -> KeyLayout.Feed.DAILY_COU;
            default -> KeyLayout.Feed.MONTHLY_FULL;
        };

        return new KeyLayout.PackageVersion(feed, packageId, versionId);
    }
}
