package uk.gov.companieshouse.addresslookup.lambda.upload.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.OrderSummary;
import uk.gov.companieshouse.release.model.ReleaseJson;

/**
 * The part of a COU data-package manifest Upload reads: identity, target and each dataset's summary.
 * Unlike {@link uk.gov.companieshouse.release.model.ReleaseManifest} it ignores {@code previous}
 * (the manifests have none since ALS-147) and requires every catalog dataset to be present, so a
 * table can never silently fall behind the chain.
 */
public record UploadManifest(
        UUID releaseId,
        LocalDate target,
        String dataPackageId,
        String versionId,
        Map<Dataset, OrderSummary> summaries) {

    public UploadManifest {
        if (releaseId == null || target == null || dataPackageId == null || versionId == null)
            throw new IllegalArgumentException("Incomplete manifest");
        // Every catalog dataset must appear, or a table could silently fall behind the chain.
        if (summaries.size() != Dataset.values().length)
            throw new IllegalArgumentException("Manifest must cover every dataset");
        summaries = Map.copyOf(summaries);
    }

    public static UploadManifest read(JsonNode node, String expectedPackageId) {
        if (!node.isObject())
            throw new IllegalArgumentException("Manifest must be an object");
        if (!"COU".equals(text(node, "mode")))
            throw new IllegalArgumentException("Expected a COU manifest");
        UUID releaseId = UUID.fromString(text(node, "releaseId"));
        LocalDate target = LocalDate.parse(text(node, "target"));
        String dataPackageId = text(node, "dataPackageId");
        if (!dataPackageId.equals(expectedPackageId))
            throw new IllegalArgumentException(
                    "Manifest package " + dataPackageId + " is not " + expectedPackageId);
        String versionId = text(node, "versionId");

        var summaries = new EnumMap<Dataset, OrderSummary>(Dataset.class);
        for (var dataset : Dataset.values()) {
            JsonNode summary = node.path(dataset.datasetName()).path("summary");
            if (summary.isMissingNode() || summary.isNull())
                throw new IllegalArgumentException(
                        "Manifest has no summary for " + dataset.datasetName());
            try {
                summaries.put(dataset, ReleaseJson.MAPPER.treeToValue(summary, OrderSummary.class));
            } catch (IOException e) {
                throw new IllegalArgumentException(
                        "Invalid summary for " + dataset.datasetName(), e);
            }
        }
        return new UploadManifest(releaseId, target, dataPackageId, versionId, summaries);
    }

    private static String text(JsonNode node, String field) {
        if (!node.path(field).isTextual() || node.path(field).asText().isBlank())
            throw new IllegalArgumentException("Missing " + field);
        return node.path(field).asText();
    }
}
