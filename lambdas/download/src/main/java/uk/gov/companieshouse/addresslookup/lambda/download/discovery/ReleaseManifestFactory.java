package uk.gov.companieshouse.addresslookup.lambda.download.discovery;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.PermanentFailureException;
import uk.gov.companieshouse.release.model.DatasetDefault;
import uk.gov.companieshouse.release.model.Download;
import uk.gov.companieshouse.release.model.PackageVersionData;
import uk.gov.companieshouse.release.model.ReleaseManifest;

/**
 * Builds the release manifest of a version. The release ID is a name-based UUID of the manifest
 * content, so the same version always gets the same ID.
 */
final class ReleaseManifestFactory {
    private final ObjectMapper objectMapper;

    ReleaseManifestFactory(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    ReleaseManifest create(
            PackageVersionData version,
            String dataPackageId,
            LocalDate targetDate,
            Map<DatasetDefault, DatasetDownloads> downloads,
            Map<String, OrderSummary> orderSummaries)
            throws PermanentFailureException {
        ObjectNode content = objectMapper.createObjectNode();
        content.put("mode", version.supplyType().name());
        content.put("target", targetDate.format(DateTimeFormatter.ISO_DATE));
        content.put("dataPackageId", dataPackageId);
        content.put("versionId", version.id());
        downloads.forEach(
                (dataset, files) -> content.set(
                        dataset.name(), datasetNode(files.zip(), orderSummaries.get(dataset.name()))));

        ObjectNode manifest =
                objectMapper.createObjectNode().put("releaseId", releaseId(content).toString()).setAll(content);
        return ReleaseManifest.read(manifest);
    }

    private ObjectNode datasetNode(Download zip, OrderSummary orderSummary) {
        ObjectNode zipNode =
                objectMapper.createObjectNode()
                        .put("fileName", zip.fileName())
                        .put("url", zip.url())
                        .put("md5", zip.md5())
                        .put("size", zip.size());
        ObjectNode datasetNode = objectMapper.createObjectNode();
        datasetNode.set("zip", zipNode);
        datasetNode.set("summary", objectMapper.valueToTree(orderSummary));
        return datasetNode;
    }

    // Package-private: tests pin that existing release IDs never change.
    UUID releaseId(JsonNode content) throws PermanentFailureException {
        JsonNode identity = content.deepCopy();
        // Size is validation metadata. Exclude it to keep existing release IDs.
        identity.findValues("zip").forEach(zip -> ((ObjectNode) zip).remove(List.of("url", "size")));
        try {
            return UUID.nameUUIDFromBytes(
                    objectMapper.writeValueAsString(identity).getBytes(StandardCharsets.UTF_8));
        } catch (JsonProcessingException e) {
            throw PermanentFailureException.builder()
                    .description("Failed to parse manifest to derive ReleaseId")
                    .cause(e)
                    .build();
        }
    }
}
