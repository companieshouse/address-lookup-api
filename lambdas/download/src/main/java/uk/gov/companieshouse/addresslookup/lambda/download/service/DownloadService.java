package uk.gov.companieshouse.addresslookup.lambda.download.service;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.required;

import com.amazonaws.services.lambda.runtime.Context;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.S3Client;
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

    // lastError of a file the time guard did not start (see RunTimeGuard).
    static final String TIME_GUARD_LAST_ERROR = TimeGuardStop.LAST_ERROR;

    // The largest file (about 10 GB). It is downloaded first, so it begins at the start of a run.
    private static final String FIRST_DATASET = "add_gb_builtaddress";

    private final AcquisitionProperties properties;
    private final ReleaseStore store;
    private final FileDownloader fileDownloader;

    @Autowired
    public DownloadService(S3Client s3, OsClient os, AcquisitionProperties properties) {
        this(s3, os, properties, Thread::sleep);
    }

    DownloadService(
            S3Client s3,
            OsClient os,
            AcquisitionProperties properties,
            FileDownloader.RetryWait retryWait) {
        this.properties = properties;
        store = new ReleaseStore(s3);
        fileDownloader = new FileDownloader(s3, os, properties.maxZipBytes(), retryWait);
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
                                "remaining_millis", timeGuardStop.remainingMillis(),
                                "required_millis", timeGuardStop.requiredMillis()));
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
            String landingBucket, JsonNode manifest, RunTimeGuard timeGuard)
            throws PermanentFailureException,
            TransientFailureException,
            NeedsAttentionException,
            TimeGuardStop {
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
        fileDownloader.downloadIfMissing(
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
            throws PermanentFailureException,
            TransientFailureException,
            NeedsAttentionException,
            TimeGuardStop {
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

        fileDownloader.downloadIfMissing(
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
    private static ReleaseManifest validatePlan(DownloadPlan downloadPlan) {
        check(downloadPlan != null, "Missing download plan");
        check(downloadPlan.manifest() != null, "Missing manifest entry");
        return downloadPlan.manifest();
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

        KeyLayout.Feed feed = switch (mode) {
            case SupplyType.COU -> KeyLayout.Feed.DAILY_COU;
            default -> KeyLayout.Feed.MONTHLY_FULL;
        };

        return new KeyLayout.PackageVersion(feed, packageId, versionId);
    }
}
