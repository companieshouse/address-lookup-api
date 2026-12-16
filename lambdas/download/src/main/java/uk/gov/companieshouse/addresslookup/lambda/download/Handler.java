package uk.gov.companieshouse.addresslookup.lambda.download;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.detail;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.getExceptionText;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadPlan;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse;
import uk.gov.companieshouse.addresslookup.lambda.download.service.DiscoveryService;
import uk.gov.companieshouse.addresslookup.lambda.download.service.DownloadService;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.AbstractLambdaFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.AcquisitionApplication;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.ReleaseManifest;
import uk.gov.companieshouse.release.model.SupplyType;

/**
 * Every run returns a JSON result (ALS-147). A failure does not fail the Lambda. It gives the
 * status IN_PROGRESS or NEEDS_ATTENTION and an ERROR log with a reason code.
 */
public final class Handler implements RequestHandler<Map<String, Object>, DownloadResponse> {
    static final String RUN_FAILED_MESSAGE = "Download run failed";

    private static final Logger LOG = LoggerFactory.getLogger(Handler.class.getName());

    private final DiscoveryService discoveryService = AcquisitionApplication.start(DiscoveryService.class);
    private final DownloadService service = AcquisitionApplication.start(DownloadService.class);

    @Override
    public DownloadResponse handleRequest(Map<String, Object> request, Context context) {
        ReleaseManifest releaseManifest = null;
        try {
            DownloadPlan downloadPlan = discoveryService.discover(request);
            releaseManifest = downloadPlan.manifest();
            return service.download(downloadPlan, context);
        } catch (Exception failure) {
            return failureResponse(request, releaseManifest, failure);
        }
    }

    // Mode and version come from the manifest when discovery has finished. Otherwise they come
    // from the request. The version is only in the request for FULL mode. No file of the version
    // is counted here, because a failure here is not tied to one file download.
    private DownloadResponse failureResponse(
            Map<String, Object> request, ReleaseManifest releaseManifest, Exception failure) {
        SupplyType mode;
        DownloadResponse.Version version;
        if (releaseManifest != null) {
            mode = releaseManifest.type();
            version =
                    new DownloadResponse.Version(
                            releaseManifest.dataPackageId(), releaseManifest.versionId());
        } else {
            JsonNode requestDetail = requestDetailOrEmpty(request);
            mode = modeOrNull(requestDetail.path("mode").asText());
            version = requestVersionOrNull(requestDetail.path("versions"));
        }
        String versionId = version == null ? null : version.version_id();
        RunFailure runFailure = RunFailure.from(failure);
        String failedFileName =
                failure instanceof NeedsAttentionException needsAttention
                        ? needsAttention.fileName()
                        : null;

        LOG.error(
                RUN_FAILED_MESSAGE,
                failure,
                failureLogFields(failure, runFailure, mode, versionId, failedFileName));

        // reason is set only for NEEDS_ATTENTION. It keeps the code of the failure, for example
        // FEED_MISMATCH.
        String reason =
                runFailure.status() == DownloadResponse.Status.NEEDS_ATTENTION
                        ? runFailure.reasonCode()
                        : null;
        return new DownloadResponse(
                runFailure.status(),
                mode,
                discoveryService.feed(),
                reason,
                version,
                0,
                0,
                List.of());
    }

    private static DownloadResponse.Version requestVersionOrNull(JsonNode versionsNode) {
        JsonNode dataPackageNode = versionsNode.path("data_package");
        JsonNode versionIdNode = versionsNode.path("version_id");
        if (!dataPackageNode.isTextual() && !versionIdNode.isTextual()) {
            return null;
        }
        return new DownloadResponse.Version(
                dataPackageNode.isTextual() ? dataPackageNode.asText() : null,
                versionIdNode.isTextual() ? versionIdNode.asText() : null);
    }

    private static JsonNode requestDetailOrEmpty(Map<String, Object> request) {
        if (request == null) {
            return JSON.createObjectNode();
        }
        try {
            return detail(request);
        } catch (IllegalArgumentException invalidDetail) {
            return JSON.createObjectNode();
        }
    }

    private static SupplyType modeOrNull(String modeText) {
        for (SupplyType supplyType : SupplyType.values()) {
            if (supplyType.name().equals(modeText)) {
                return supplyType;
            }
        }
        return null;
    }

    // Absent values are left out of the log fields.
    private static Map<String, Object> failureLogFields(
            Exception failure,
            RunFailure runFailure,
            SupplyType mode,
            String versionId,
            String failedFileName) {
        Map<String, Object> logFields = new HashMap<>();
        logFields.put("status", runFailure.status().name());
        logFields.put("reason_code", runFailure.reasonCode());
        logFields.put("Error", getExceptionText(failure));
        if (mode != null) {
            logFields.put("mode", mode.name());
        }
        if (versionId != null) {
            logFields.put("version_id", versionId);
        }
        if (failedFileName != null) {
            logFields.put("file_name", failedFileName);
        }
        if (failure instanceof AbstractLambdaFailureException lambdaFailure) {
            String failureReleaseId = lambdaFailure.releaseId();
            Dataset failureDataset = lambdaFailure.dataset();
            if (failureReleaseId != null) {
                logFields.put("release_id", failureReleaseId);
            }
            if (failureDataset != null) {
                logFields.put("dataset", failureDataset.datasetName());
            }
        }
        return logFields;
    }
}
