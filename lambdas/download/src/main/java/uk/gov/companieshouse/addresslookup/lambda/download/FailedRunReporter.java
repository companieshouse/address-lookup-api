package uk.gov.companieshouse.addresslookup.lambda.download;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.getExceptionText;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import uk.gov.companieshouse.addresslookup.lambda.download.discovery.DiscoveryRequest;
import uk.gov.companieshouse.addresslookup.lambda.download.failure.NeedsAttentionException;
import uk.gov.companieshouse.addresslookup.lambda.download.failure.RunFailure;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.AbstractLambdaFailureException;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;
import uk.gov.companieshouse.release.model.ReleaseManifest;
import uk.gov.companieshouse.release.model.SupplyType;

/**
 * Turns a failed run into its ERROR log and its IN_PROGRESS or NEEDS_ATTENTION result. No file of
 * the version is counted, because a failure here is not tied to one file download.
 */
final class FailedRunReporter {
    static final String RUN_FAILED_MESSAGE = "Download run failed";

    private static final Logger LOG = LoggerFactory.getLogger(FailedRunReporter.class.getName());

    // The function's FEED, read when a failure is reported.
    private final Supplier<String> feed;

    FailedRunReporter(Supplier<String> feed) {
        this.feed = feed;
    }

    /** {@code manifest} is null when the run failed before discovery finished. */
    DownloadResponse report(Map<String, Object> request, ReleaseManifest manifest, Exception failure) {
        RunVersion runVersion = manifest != null ? RunVersion.of(manifest) : RunVersion.of(request);
        RunFailure runFailure = RunFailure.from(failure);
        LOG.error(RUN_FAILED_MESSAGE, failure, logFields(failure, runFailure, runVersion));

        // reason is set only for NEEDS_ATTENTION. It keeps the code of the failure, for example
        // FEED_MISMATCH.
        String reason =
                runFailure.status() == DownloadResponse.Status.NEEDS_ATTENTION ? runFailure.reasonCode() : null;
        return new DownloadResponse(
                runFailure.status(), runVersion.mode(), feed.get(), reason, runVersion.version(), 0, 0, List.of());
    }

    /**
     * Mode and version come from the manifest when discovery has finished. Otherwise they come
     * from the request, where the version is present only for FULL mode. Either may be null.
     */
    private record RunVersion(SupplyType mode, DownloadResponse.Version version) {
        static RunVersion of(ReleaseManifest manifest) {
            return new RunVersion(
                    manifest.type(), new DownloadResponse.Version(manifest.dataPackageId(), manifest.versionId()));
        }

        static RunVersion of(Map<String, Object> request) {
            DiscoveryRequest discoveryRequest = DiscoveryRequest.bestEffort(request);
            boolean noVersion = discoveryRequest.dataPackage() == null && discoveryRequest.versionId() == null;
            return new RunVersion(
                    discoveryRequest.mode(),
                    noVersion
                            ? null
                            : new DownloadResponse.Version(discoveryRequest.dataPackage(), discoveryRequest.versionId()));
        }

        String versionId() {
            return version == null ? null : version.version_id();
        }
    }

    // Absent values are left out of the log fields.
    private static Map<String, Object> logFields(Exception failure, RunFailure runFailure, RunVersion runVersion) {
        Map<String, Object> logFields = new HashMap<>();
        logFields.put("status", runFailure.status().name());
        logFields.put("reason_code", runFailure.reasonCode());
        logFields.put("Error", getExceptionText(failure));
        if (runVersion.mode() != null) {
            logFields.put("mode", runVersion.mode().name());
        }
        putIfPresent(logFields, "version_id", runVersion.versionId());
        if (failure instanceof NeedsAttentionException needsAttention) {
            putIfPresent(logFields, "file_name", needsAttention.fileName());
        }
        if (failure instanceof AbstractLambdaFailureException lambdaFailure) {
            putIfPresent(logFields, "release_id", lambdaFailure.releaseId());
            if (lambdaFailure.dataset() != null) {
                logFields.put("dataset", lambdaFailure.dataset().datasetName());
            }
        }
        return logFields;
    }

    private static void putIfPresent(Map<String, Object> logFields, String field, String value) {
        if (value != null) {
            logFields.put(field, value);
        }
    }
}
