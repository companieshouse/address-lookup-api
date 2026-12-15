package uk.gov.companieshouse.addresslookup.lambda.download.service;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.getExceptionText;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.required;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.sanitizeUrl;

import com.amazonaws.services.lambda.runtime.Context;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.download.NeedsAttentionException;
import uk.gov.companieshouse.addresslookup.lambda.download.RunFailure;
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
import uk.gov.companieshouse.release.model.ReleaseManifest;
import uk.gov.companieshouse.release.model.SupplyType;

@Component
public final class DownloadService {
    private static final Logger LOG = LoggerFactory.getLogger(DownloadService.class.getName());
    private static final String DOWNLOAD_COMMAND_DATASET = "dataset";
    private static final String MANIFEST_EVENT_FIELD =  "manifest";
    private static final String LOG_RELEASE_ID = "release_id";
    static final String DOWNLOAD_FILE_FAILED_MESSAGE = "Download file failed";

    private static final String ZIP_FILE_UPLOAD_ERROR_MESSAGE =
            "Error occurred whilst attempting to verify if the ZIP file has previously been stored"
                    + " in the S3 bucket.";

    private static final String REASON_CODE_ZIP_FILE_UPLOAD_FAILURE = "ZIP_FILE_UPLOAD_FAILURE";

    private static final int MAX_INTEGRITY_ATTEMPTS = 2;

    // terraform/groups/s3 expires Landing objects with this tag after landing_retention_days.
    static final String RETENTION_TAGGING = "retention=download";

    private final S3Client s3;
    private final OsClient os;
    private final AcquisitionProperties properties;

    private final ReleaseStore store;

    public DownloadService(S3Client s3, OsClient os, AcquisitionProperties properties) {
        this.s3 = s3;
        this.os = os;
        this.properties = properties;
        store = new ReleaseStore(s3);
        AcquisitionProperties.required(properties.landingBucket(), "LANDING_BUCKET");
    }

    public DownloadResponse download(Map<String, Object> event, Context context) {

        ReleaseManifest releaseManifest = validateEvent(event);
        JsonNode manifestNode = manifestToJsonNode(releaseManifest);
        String manifestReleaseId = releaseManifest.id().toString();
        KeyLayout.PackageVersion packageVersion = derivePackageVersionFromManifest(releaseManifest);

        String landingBucket = properties.landingBucket();

        int filesDone = 0;
        List<String> filesFailed = new ArrayList<>();
        DownloadResponse.Status failureStatus = null;

        for (DatasetDefault dataset : properties.datasets()) {
            try {
                processDataSet(dataset.name(), manifestReleaseId, packageVersion,
                        landingBucket, manifestNode, context);
                filesDone++;
            } catch (Exception failure) {
                // A failed file does not stop the run. It is downloaded again on the next run.
                RunFailure runFailure = RunFailure.from(failure);
                String failedFileName =
                        failure instanceof NeedsAttentionException needsAttention
                                        && needsAttention.fileName() != null
                                ? needsAttention.fileName()
                                : dataset.name() + ".zip";
                LOG.error(
                        DOWNLOAD_FILE_FAILED_MESSAGE,
                        failure,
                        Map.of(
                                "status", runFailure.status().name(),
                                "reason_code", runFailure.reasonCode(),
                                LOG_RELEASE_ID, manifestReleaseId,
                                DOWNLOAD_COMMAND_DATASET, dataset.name(),
                                "file_name", failedFileName));
                filesFailed.add(failedFileName);
                failureStatus = RunFailure.moreUrgent(failureStatus, runFailure.status());
                if (Thread.currentThread().isInterrupted()) {
                    // The run is being stopped. The other files stay for the next run.
                    break;
                }
            }
        }

        int filesRemaining = properties.datasets().size() - filesDone;
        DownloadResponse.Status status;
        if (failureStatus != null) {
            status = failureStatus;
        } else {
            // Every file is present, so write the manifest last. An existing manifest is never
            // replaced (ifNoneMatch). The result is COMPLETE even if nothing was downloaded.
            String manifestKey = KeyLayout.dataPackageManifestKey(packageVersion);
            store.immutable(landingBucket, manifestKey, manifestNode);
            LOG.info(
                    "Manifest in place",
                    Map.of(LOG_RELEASE_ID, manifestReleaseId, "s3_key", manifestKey));
            status = DownloadResponse.Status.COMPLETE;
        }

        return new DownloadResponse(status, releaseManifest.type(),
                releaseManifest.versionId(), filesDone, filesRemaining,
                filesFailed);
    }

    private void processDataSet(String dataset, String manifestReleaseId, KeyLayout.PackageVersion packageVersion,
                                String landingBucket, JsonNode manifest, Context context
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
        var evidence =
                readChecksumEvidence(store, landingBucket, zipUploadS3Path, dataset);
        if (evidence != null
                && expectedDatasetMd5.equalsIgnoreCase(evidence.path("md5").asText())
                && (expectedSizeBytes == null
                        || expectedSizeBytes == evidence.path("bytes").asLong(-1))
                && store.exists(landingBucket, zipUploadS3Path)
                && store.version(landingBucket, zipUploadS3Path)
                .equals(evidence.path("versionId").asText())) {
            LOG.info("Download already present", Map.of("s3_key", zipUploadS3Path));
            return;
        }

        String sanitizedDatasetUrl = sanitizeUrl(datasetUrl);
        LOG.info(
                "Download started",
                Map.of(
                        LOG_RELEASE_ID,
                        Objects.toString(manifestReleaseId),
                        DOWNLOAD_COMMAND_DATASET,
                        Objects.toString(dataset),
                        "file_name",
                        datasetFileName,
                        "source_url",
                        sanitizedDatasetUrl));

        // StreamingS3 validates the size and MD5 before completing the multipart upload.
        StreamingS3.Uploaded upload =
                getUpload(
                        datasetUrl,
                        context,
                        landingBucket,
                        zipUploadS3Path,
                        expectedDatasetMd5,
                        expectedSizeBytes,
                        manifestReleaseId,
                        dataset);

        LOG.info(
                "Download completed",
                Map.of(
                        LOG_RELEASE_ID,
                        Objects.toString(manifestReleaseId),
                        DOWNLOAD_COMMAND_DATASET,
                        Objects.toString(dataset),
                        "s3_key",
                        Objects.toString(upload.key())));
    }

    private static ReleaseManifest validateEvent(Map<String, Object> event) {
        check(event != null, "Missing download event");

        check(event.containsKey(MANIFEST_EVENT_FIELD) &&
                event.get(MANIFEST_EVENT_FIELD) != null &&
                        event.get(MANIFEST_EVENT_FIELD) instanceof ReleaseManifest
                , "Missing manifest entry");

        return (ReleaseManifest)(event.get(MANIFEST_EVENT_FIELD));
    }

    private StreamingS3.Uploaded getUpload(
            String datasetUrl,
            Context context,
            String landingBucket,
            String zipUploadS3Path,
            String expectedDatasetMd5,
            Long expectedSizeBytes,
            String manifestReleaseId,
            String downloadCommandDataset)
            throws TransientFailureException, PermanentFailureException {

        String datasetFileName = downloadCommandDataset + ".zip";
        Exception lastIntegrityMismatch = null;
        // A size or MD5 mismatch is retried once in the same run.
        for (int attempt = 1; attempt <= MAX_INTEGRITY_ATTEMPTS; attempt++) {
            try (var inputStream = os.download(datasetUrl)) {
                return new StreamingS3(s3, context::getRemainingTimeInMillis)
                        .putOverwrite(
                                inputStream,
                                landingBucket,
                                zipUploadS3Path,
                                expectedDatasetMd5,
                                expectedSizeBytes,
                                properties.maxZipBytes(),
                                RETENTION_TAGGING);
            } catch (StreamingS3.ChecksumMismatchException | StreamingS3.SizeMismatchException e) {
                lastIntegrityMismatch = e;
                LOG.info(
                        "Integrity mismatch on download attempt",
                        Map.of(
                                DOWNLOAD_COMMAND_DATASET, downloadCommandDataset,
                                "attempt", attempt,
                                "s3_key", zipUploadS3Path));
            } catch (OsHttpStatusException exception) {
                NeedsAttentionException needsAttention =
                        NeedsAttentionException.fromOsStatus(exception, datasetFileName);
                if (needsAttention != null) {
                    throw needsAttention;
                }
                throw exception;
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
            } catch (IOException exception) {
                throw TransientFailureException.builder()
                        .description(exception.getMessage())
                        .cause(exception)
                        .dataset(Dataset.named(downloadCommandDataset))
                        .reasonCode(REASON_CODE_ZIP_FILE_UPLOAD_FAILURE)
                        .releaseId(manifestReleaseId)
                        .build();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw TransientFailureException.builder()
                        .description(exception.getMessage())
                        .cause(exception)
                        .dataset(Dataset.named(downloadCommandDataset))
                        .reasonCode(REASON_CODE_ZIP_FILE_UPLOAD_FAILURE)
                        .releaseId(manifestReleaseId)
                        .build();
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
                        + zipUploadS3Path,
                lastIntegrityMismatch);
    }

    private JsonNode readChecksumEvidence(
            ReleaseStore store, String landingBucket, String zipKey, String dataset)
            throws TransientFailureException {
        try {
            return store.read(landingBucket, KeyLayout.checksumKey(zipKey));
        } catch (IOException ioException) {
            throw TransientFailureException.builder()
                    .description("Failed to read ZIP checksum evidence")
                    .dataset(Dataset.named(dataset))
                    .cause(ioException)
                    .reasonCode("FAILED_TO_READ_CHECKSUM_EVIDENCE")
                    .build();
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
