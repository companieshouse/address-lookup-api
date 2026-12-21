package uk.gov.companieshouse.addresslookup.lambda.download.transfer;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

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
import uk.gov.companieshouse.addresslookup.lambda.download.discovery.DownloadPlan;
import uk.gov.companieshouse.addresslookup.lambda.download.failure.NeedsAttentionException;
import uk.gov.companieshouse.addresslookup.lambda.download.failure.RunFailure;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.AcquisitionProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsClient;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsHttpStatusException;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.ReleaseStore;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;
import uk.gov.companieshouse.release.model.DatasetDefault;
import uk.gov.companieshouse.release.model.ReleaseManifest;
import uk.gov.companieshouse.release.model.SupplyType;

/**
 * Downloads every listed file of a version to Landing, one file at a time, then writes the
 * manifest once every file is present. A failed file does not stop the run.
 */
@Component
public final class DownloadService {
    private static final Logger LOG = LoggerFactory.getLogger(DownloadService.class.getName());
    private static final String LOG_DATASET = "dataset";
    private static final String LOG_RELEASE_ID = "release_id";
    private static final String LOG_FILE_NAME = "file_name";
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
        check(downloadPlan != null, "Missing download plan");
        ReleaseManifest manifest = downloadPlan.manifest();
        check(manifest != null, "Missing manifest entry");
        JsonNode manifestNode = manifestJson(manifest);
        var run =
                new DownloadRun(
                        manifest.id().toString(),
                        packageVersion(manifest),
                        properties.landingBucket(),
                        new RunTimeGuard(context));

        var report = new RunReport();
        for (DatasetDefault dataset : downloadOrder(properties.datasets())) {
            downloadDataset(dataset.name(), downloadPlan, manifestNode, run, report);
        }

        DownloadResponse.Status status = report.failureStatus().orElse(null);
        if (status == null) {
            writeManifest(manifestNode, run);
            status = DownloadResponse.Status.COMPLETE;
        }
        // Every failure here is tied to one file download (ALS-142 code in the log).
        String reason = status == DownloadResponse.Status.NEEDS_ATTENTION ? DOWNLOAD_FAILED : null;
        return new DownloadResponse(
                status,
                manifest.type(),
                properties.feed(),
                reason,
                new DownloadResponse.Version(manifest.dataPackageId(), manifest.versionId()),
                report.filesDone(),
                properties.datasets().size() * FILES_PER_DATASET - report.filesDone(),
                report.failedFiles());
    }

    // The ZIP, then the order summary. A ZIP that is not done leaves its order summary not started.
    private void downloadDataset(
            String dataset, DownloadPlan plan, JsonNode manifestNode, DownloadRun run, RunReport report) {
        String zipFileName = ListedFile.zipFileName(dataset);
        String orderSummaryFileName = ListedFile.orderSummaryFileName(dataset);
        if (report.stopped()) {
            report.notStarted(zipFileName);
            report.notStarted(orderSummaryFileName);
            return;
        }
        String currentFileName = zipFileName;
        try {
            LOG.info(
                    "Download command accepted",
                    Map.of(LOG_RELEASE_ID, Objects.toString(run.releaseId()), LOG_DATASET, dataset));
            fileDownloader.downloadIfMissing(ListedFile.zip(dataset, manifestNode, run.packageVersion()), run);
            report.fileDone();
            currentFileName = orderSummaryFileName;
            fileDownloader.downloadIfMissing(
                    ListedFile.orderSummary(
                            dataset, plan.orderSummaryDownloads().get(dataset), run.packageVersion()),
                    run);
            report.fileDone();
        } catch (TimeGuardStop timeGuardStop) {
            // Not a failure. The run stops and the other files stay for the next run.
            logTimeGuardStop(timeGuardStop, run, dataset, currentFileName);
            report.stoppedByTimeGuard(currentFileName);
            notStartedIfZip(report, currentFileName, zipFileName, orderSummaryFileName);
        } catch (Exception failure) {
            // A failed file is downloaded again on the next run. An interrupt stops the run.
            RunFailure runFailure = RunFailure.from(failure);
            report.failed(
                    fileFailure(failure, runFailure, run.releaseId(), dataset, currentFileName),
                    runFailure.status(),
                    Thread.currentThread().isInterrupted());
            notStartedIfZip(report, currentFileName, zipFileName, orderSummaryFileName);
        }
    }

    private static void notStartedIfZip(
            RunReport report, String currentFileName, String zipFileName, String orderSummaryFileName) {
        if (currentFileName.equals(zipFileName)) {
            report.notStarted(orderSummaryFileName);
        }
    }

    // Every file is present, so write the manifest last. An existing manifest is never replaced
    // (ifNoneMatch). The result is COMPLETE even if nothing was downloaded.
    private void writeManifest(JsonNode manifestNode, DownloadRun run) {
        String manifestKey = KeyLayout.dataPackageManifestKey(run.packageVersion());
        store.immutable(run.landingBucket(), manifestKey, manifestNode);
        LOG.info("Manifest in place", Map.of(LOG_RELEASE_ID, run.releaseId(), "s3_key", manifestKey));
    }

    private static void logTimeGuardStop(
            TimeGuardStop timeGuardStop, DownloadRun run, String dataset, String fileName) {
        LOG.info(
                "Time guard stopped the run",
                Map.of(
                        LOG_RELEASE_ID, run.releaseId(),
                        LOG_DATASET, dataset,
                        LOG_FILE_NAME, fileName,
                        "remaining_millis", timeGuardStop.remainingMillis(),
                        "required_millis", timeGuardStop.requiredMillis()));
    }

    private static DownloadResponse.FailedFile fileFailure(
            Exception failure, RunFailure runFailure, String releaseId, String dataset, String currentFileName) {
        String failedFileName =
                failure instanceof NeedsAttentionException needsAttention && needsAttention.fileName() != null
                        ? needsAttention.fileName()
                        : currentFileName;
        LOG.error(
                DOWNLOAD_FILE_FAILED_MESSAGE,
                failure,
                Map.of(
                        "status", runFailure.status().name(),
                        "reason_code", runFailure.reasonCode(),
                        LOG_RELEASE_ID, releaseId,
                        LOG_DATASET, dataset,
                        LOG_FILE_NAME, failedFileName));
        return new DownloadResponse.FailedFile(
                failedFileName,
                runFailure.status() == DownloadResponse.Status.NEEDS_ATTENTION,
                lastError(failure, runFailure));
    }

    // FIRST_DATASET first. The other datasets keep their configured order (the sort is stable).
    private static List<DatasetDefault> downloadOrder(List<DatasetDefault> datasets) {
        List<DatasetDefault> orderedDatasets = new ArrayList<>(datasets);
        orderedDatasets.sort(Comparator.comparing(dataset -> !FIRST_DATASET.equals(dataset.name())));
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

    private static JsonNode manifestJson(ReleaseManifest manifest) {
        try {
            return manifest.json();
        } catch (IOException ex) {
            throw new IllegalArgumentException("Invalid manifest entry", ex);
        }
    }

    private static KeyLayout.PackageVersion packageVersion(ReleaseManifest manifest) {
        KeyLayout.Feed feed =
                manifest.type() == SupplyType.COU ? KeyLayout.Feed.DAILY_COU : KeyLayout.Feed.MONTHLY_FULL;
        return new KeyLayout.PackageVersion(feed, manifest.dataPackageId(), manifest.versionId());
    }
}
