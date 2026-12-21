package uk.gov.companieshouse.addresslookup.lambda.download.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;
import static uk.gov.companieshouse.addresslookup.lambda.test.utils.TestUtils.jsonFileToJsonNode;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.PermanentFailureException;
import uk.gov.companieshouse.release.model.DatasetDefault;
import uk.gov.companieshouse.release.model.Download;
import uk.gov.companieshouse.release.model.PackageVersionData;
import uk.gov.companieshouse.release.model.ReleaseManifest;
import uk.gov.companieshouse.release.model.SupplyType;

class ReleaseManifestFactoryTest {
    private static final String MANIFEST = "example-download-lambda/download-test-manifest.json";
    private static final String MD5 = "0123456789abcdef0123456789abcdef";
    private static final LocalDate TARGET = LocalDate.of(2026, 12, 1);

    @Test
    void releaseIdIsTheNameUuidOfTheManifestWithoutZipUrls() throws Exception {
        JsonNode manifest = jsonFileToJsonNode(MANIFEST, JSON);

        assertEquals(historicalReleaseId(manifest), new ReleaseManifestFactory(JSON).releaseId(manifest));
    }

    @ParameterizedTest
    @ValueSource(longs = {471, 2147483648L})
    void addingZipSizeKeepsTheHistoricalReleaseIdAndLeavesTheInputUnchanged(long sizeBytes) throws Exception {
        JsonNode historicalManifest = jsonFileToJsonNode(MANIFEST, JSON);
        JsonNode sizedManifest = historicalManifest.deepCopy();
        sizedManifest.findValues("zip").forEach(zip -> ((ObjectNode) zip).put("size", sizeBytes));

        UUID releaseId = new ReleaseManifestFactory(JSON).releaseId(sizedManifest);

        assertEquals(historicalReleaseId(historicalManifest), releaseId);
        assertEquals(sizeBytes, sizedManifest.path("add_gb_royalmailaddress").path("zip").path("size").longValue());
    }

    // Pins the field order of the identity JSON. ObjectNode.equals ignores order, so only the hash
    // of a literal document catches a reordering that would change existing release IDs.
    @Test
    void createdManifestKeepsTheReleaseIdOfItsLiteralIdentityDocument() throws Exception {
        var dataset = new DatasetDefault("add_gb_royalmailaddress", "2.0");
        var zip = new Download("add_gb_royalmailaddress.zip", "https://api.os.uk/zip", 471, MD5);
        var orderSummaryFile =
                new Download("add_gb_royalmailaddress_orderSummary.json", "https://api.os.uk/summary", 128, MD5);
        var summary =
                new OrderSummary(
                        "add-gb-royalmailaddress",
                        "http://www.opengis.net/def/crs/EPSG/0/27700", "2.0", LocalDate.of(2026, 11, 1), TARGET, 42);
        var version =
                new PackageVersionData(
                        "130989", null, null, null, SupplyType.FULL, null, null, null, null, null, List.of(zip));
        String identity =
                "{\"mode\":\"FULL\",\"target\":\"2026-12-01\",\"dataPackageId\":\"20780\",\"versionId\":\"130989\","
                        + "\"add_gb_royalmailaddress\":{\"zip\":{\"fileName\":\"add_gb_royalmailaddress.zip\",\"md5\":\""
                        + MD5 + "\"},\"summary\":" + JSON.writeValueAsString(JSON.valueToTree(summary)) + "}}";

        ReleaseManifest manifest =
                new ReleaseManifestFactory(JSON)
                        .create(
                                version,
                                "20780",
                                TARGET,
                                Map.of(dataset, new DatasetDownloads(zip, orderSummaryFile)),
                                Map.of(dataset.name(), summary));

        assertEquals(UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)), manifest.id());
    }

    @Test
    void releaseIdFailsPermanentlyWhenTheManifestCannotBeWritten() throws Exception {
        JsonNode manifest = jsonFileToJsonNode(MANIFEST, JSON);
        ObjectMapper failingMapper = mock(ObjectMapper.class);
        when(failingMapper.writeValueAsString(any(JsonNode.class)))
                .thenThrow(new JsonParseException(null, "Error writing manifest String"));

        PermanentFailureException failure =
                assertThrows(
                        PermanentFailureException.class,
                        () -> new ReleaseManifestFactory(failingMapper).releaseId(manifest));

        assertTrue(failure.getMessage().contains("Failed to parse manifest to derive ReleaseId"));
    }

    private static UUID historicalReleaseId(JsonNode manifest) throws Exception {
        JsonNode identity = manifest.deepCopy();
        identity.findValues("zip").forEach(zip -> ((ObjectNode) zip).remove("url"));
        return UUID.nameUUIDFromBytes(JSON.writeValueAsBytes(identity));
    }
}
