package uk.gov.companieshouse.addresslookup.lambda.download.discovery;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.detail;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.required;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Arrays;
import java.util.Map;
import uk.gov.companieshouse.release.model.SupplyType;

/**
 * The run request: the mode, and for FULL mode the version to download. dataPackage and versionId
 * are null for COU mode, which finds its version from the cursor.
 */
public record DiscoveryRequest(SupplyType mode, String dataPackage, String versionId) {
    private static final String MODE_FIELD = "mode";
    private static final String VERSIONS_FIELD = "versions";
    private static final String DATA_PACKAGE_FIELD = "data_package";
    private static final String VERSION_ID_FIELD = "version_id";

    /** Parses a request detail, rejecting an unknown mode or a FULL request without a version. */
    public static DiscoveryRequest from(JsonNode detail) {
        SupplyType mode = modeOrNull(required(detail, MODE_FIELD));
        check(mode != null, "Unknown mode");
        if (mode == SupplyType.COU) {
            return new DiscoveryRequest(mode, null, null);
        }
        JsonNode versions = detail.get(VERSIONS_FIELD);
        check(versions != null, "versions node missing from request for FULL mode");
        String versionId = required(versions, VERSION_ID_FIELD);
        return new DiscoveryRequest(mode, required(versions, DATA_PACKAGE_FIELD), versionId);
    }

    /**
     * Reads what it can from a request that may be invalid, for the failure result. Never throws:
     * an unreadable field is null.
     */
    public static DiscoveryRequest bestEffort(Map<String, Object> event) {
        JsonNode detail = detailOrEmpty(event);
        JsonNode versions = detail.path(VERSIONS_FIELD);
        return new DiscoveryRequest(
                modeOrNull(detail.path(MODE_FIELD).asText()),
                textOrNull(versions.path(DATA_PACKAGE_FIELD)),
                textOrNull(versions.path(VERSION_ID_FIELD)));
    }

    private static SupplyType modeOrNull(String modeText) {
        return Arrays.stream(SupplyType.values())
                .filter(supplyType -> supplyType.name().equals(modeText))
                .findFirst()
                .orElse(null);
    }

    private static JsonNode detailOrEmpty(Map<String, Object> event) {
        if (event == null) {
            return JSON.createObjectNode();
        }
        try {
            return detail(event);
        } catch (IllegalArgumentException _) {
            return JSON.createObjectNode();
        }
    }

    private static String textOrNull(JsonNode node) {
        return node.isTextual() ? node.asText() : null;
    }
}
