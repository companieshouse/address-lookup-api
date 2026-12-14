package uk.gov.companieshouse.release.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static uk.gov.companieshouse.release.model.utils.TestUtils.jsonFileToJsonNode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class ReleaseManifestTest {

    @Test
    void testCOUManifestCreation() throws Exception {
        ReleaseManifest manifest =
                ReleaseManifest.read(
                        jsonFileToJsonNode(
                                "manifests/output-manifest-COU.json", ReleaseJson.MAPPER));

        assertNotNull(manifest);
    }

    @Test
    void testFullManifestCreation() throws Exception {
        ReleaseManifest manifest =
                ReleaseManifest.read(
                        jsonFileToJsonNode(
                                "manifests/output-manifest-Full.json", ReleaseJson.MAPPER));

        assertNotNull(manifest);
    }

    @Test
    void testJsonOutput() throws Exception {
        ReleaseManifest manifest =
                ReleaseManifest.read(
                        jsonFileToJsonNode(
                                "manifests/output-manifest-Full.json", ReleaseJson.MAPPER));

        JsonNode json = manifest.json();

        assertNotNull(json);
        assertEquals("12345678-1234-1234-1234-123456789abc", json.get("releaseId").asText());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "2026-10-05")
    void readRejectsAManifestWithPrevious(String previousDate) throws Exception {
        ObjectNode manifestNode =
                (ObjectNode)
                        jsonFileToJsonNode(
                                "manifests/output-manifest-COU.json", ReleaseJson.MAPPER);
        manifestNode.put("previous", previousDate);

        IllegalArgumentException exception =
                assertThrows(
                        IllegalArgumentException.class, () -> ReleaseManifest.read(manifestNode));

        assertEquals("Unexpected manifest field: previous", exception.getMessage());
    }
}
