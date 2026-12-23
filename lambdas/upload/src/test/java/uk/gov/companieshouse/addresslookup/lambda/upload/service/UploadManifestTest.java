package uk.gov.companieshouse.addresslookup.lambda.upload.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.OrderSummary;

/** A manifest that misses a dataset, lies about its package or is not a COU must never reach the tables. */
class UploadManifestTest {
    private static final LocalDate D1 = LocalDate.of(2026, 12, 1);
    private static final String RELEASE_ID = "11111111-1111-1111-1111-111111111111";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void rejectsADocumentThatIsNotAnObject() throws Exception {
        var document = json("[1,2]");
        var e = assertThrows(IllegalArgumentException.class, () -> UploadManifest.read(document, "26088"));

        assertEquals("Manifest must be an object", e.getMessage());
    }

    @Test
    void rejectsAMissingMode() throws Exception {
        var document = json("{\"releaseId\":\"" + RELEASE_ID + "\"}");
        var e = assertThrows(IllegalArgumentException.class, () -> UploadManifest.read(document, "26088"));

        assertEquals("Missing mode", e.getMessage());
    }

    @Test
    void rejectsAFullLoadManifest() throws Exception {
        var document = json(base("FULL"));
        var e = assertThrows(IllegalArgumentException.class, () -> UploadManifest.read(document, "26088"));

        assertEquals("Expected a COU manifest", e.getMessage());
    }

    @Test
    void rejectsAManifestFromAnotherPackage() throws Exception {
        var document = json(base("COU", "99999"));
        var e = assertThrows(IllegalArgumentException.class, () -> UploadManifest.read(document, "26088"));

        assertEquals("Manifest package 99999 is not 26088", e.getMessage());
    }

    @Test
    void rejectsAManifestWithNoSummaryForADataset() throws Exception {
        var document = json(base("COU"));
        var e = assertThrows(IllegalArgumentException.class, () -> UploadManifest.read(document, "26088"));

        assertEquals("Manifest has no summary for " + Dataset.values()[0].datasetName(), e.getMessage());
    }

    @Test
    void theConstructorRejectsIncompleteIdentity() {
        var incomplete = summaries(1);
        var e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new UploadManifest(null, D1, "26088", "v1", incomplete));

        assertEquals("Incomplete manifest", e.getMessage());
    }

    @Test
    void theConstructorRejectsPartialDatasetCoverage() {
        var releaseId = UUID.fromString(RELEASE_ID);
        var partial = summaries(1);
        var e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new UploadManifest(releaseId, D1, "26088", "v1", partial));

        assertEquals("Manifest must cover every dataset", e.getMessage());
    }

    private static String base(String mode) {
        return base(mode, "26088");
    }

    private static String base(String mode, String dataPackageId) {
        return """
                {"mode":"%s","releaseId":"%s","target":"2026-12-01","dataPackageId":"%s","versionId":"v1"}
                """.formatted(mode, RELEASE_ID, dataPackageId);
    }

    private static EnumMap<Dataset, OrderSummary> summaries(int count) {
        var summaries = new EnumMap<Dataset, OrderSummary>(Dataset.class);
        var datasets = Dataset.values();
        for (int i = 0; i < count; i++)
            summaries.put(
                    datasets[i],
                    new OrderSummary(
                            datasets[i].datasetName().replace('_', '-'),
                            "http://www.opengis.net/def/crs/EPSG/0/27700",
                            "1.0",
                            LocalDate.of(2026, 11, 30),
                            D1,
                            0));
        return summaries;
    }

    private static JsonNode json(String document) throws Exception {
        return JSON.readTree(document);
    }
}
