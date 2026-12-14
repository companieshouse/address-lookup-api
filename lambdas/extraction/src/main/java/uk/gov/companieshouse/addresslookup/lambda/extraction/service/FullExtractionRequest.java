package uk.gov.companieshouse.addresslookup.lambda.extraction.service;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;

record FullExtractionRequest(String mode, String packageId, String versionId) {
    static FullExtractionRequest parse(Map<String, Object> event) {
        check(event != null, "Missing extraction request");
        JsonNode request = JSON.valueToTree(event);
        String mode = required(request, "mode");
        check("FULL".equals(mode), "Unsupported extraction mode");
        JsonNode versions = request.path("versions");
        String packageId = required(versions, "data_package");
        String versionId = required(versions, "version_id");
        check(packageId.matches("\\d+") && versionId.matches("\\d+"), "Invalid package or version ID");
        return new FullExtractionRequest(mode, packageId, versionId);
    }

    ExtractionResult.Version version() {
        return new ExtractionResult.Version(packageId, versionId);
    }
}
