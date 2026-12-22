package uk.gov.companieshouse.addresslookup.lambda.extraction.service.manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.ReleaseStore;
import uk.gov.companieshouse.addresslookup.lambda.shared.testsupport.FakeS3;

final class FullManifestAndInputFileTest {
    private static final String PREFIX = "landing/monthly_full/1/2/";
    private static final String DOWNLOADS = PREFIX + "downloads/";
    private static final String DATASET = "add_isl_royalmailaddress";
    private static final String ZIP = DOWNLOADS + DATASET + ".zip";
    private static final String SUMMARY = DOWNLOADS + DATASET + "_orderSummary.json";
    private static final String PENDING_ZIP = entry("ZIP", "PENDING", "[]", "");
    private static final String PENDING_SUMMARY = entry("ORDER_SUMMARY", "PENDING", "[]", "");

    private FakeS3 fake;
    private ReleaseStore store;

    @BeforeEach
    void setUp() {
        fake = new FakeS3();
        store = new ReleaseStore(fake.client());
    }

    private static JsonNode json(String value) throws Exception {
        return RuntimeSupport.JSON.readTree(value);
    }

    private static String manifest(String mode, String previous) {
        return ("{\"mode\":\"%s\",\"dataPackageId\":\"1\",\"versionId\":\"2\","
                + "\"previous\":%s,\"previousVersionId\":\"1\","
                + "\"%s\":{\"summary\":{},\"zip\":{\"fileName\":\"%s.zip\"}}}")
                .formatted(mode, previous, DATASET, DATASET);
    }

    private void putManifest(String body) {
        fake.objects.put(
                PREFIX + "manifest/data_package_manifest.json", body.getBytes(StandardCharsets.UTF_8));
    }

    private static String entry(String type, String status, String outputs, String extra) {
        return ("{\"versionId\":\"v\",\"featureType\":\"%s\",\"type\":\"%s\",\"status\":\"%s\","
                + "\"outputKeys\":%s%s}")
                .formatted(DATASET, type, status, outputs, extra);
    }

    private static String state(String zipEntry, String summaryEntry, boolean complete) {
        return "{\"complete\":%s,\"files\":{\"%s\":%s,\"%s\":%s}}"
                .formatted(complete, ZIP, zipEntry, SUMMARY, summaryEntry);
    }

    @Test
    void loadReturnsNullUntilManifestLands() throws Exception {
        assertNull(FullManifest.load(store, "b", PREFIX, "1", "2"));
    }

    @Test
    void loadAcceptsFullManifestWithoutPredecessor() throws Exception {
        putManifest(manifest("FULL", "null"));
        assertNotNull(FullManifest.load(store, "b", PREFIX, "1", "2"));
        putManifest("{\"mode\":\"FULL\",\"dataPackageId\":\"1\",\"versionId\":\"2\"}");
        assertNotNull(FullManifest.load(store, "b", PREFIX, "1", "2"));
    }

    @Test
    void loadRejectsMissingModeOrNonFullManifest() {
        putManifest("{\"dataPackageId\":\"1\",\"versionId\":\"2\"}");
        assertThrows(
                IllegalArgumentException.class, () -> FullManifest.load(store, "b", PREFIX, "1", "2"));
        putManifest(manifest("MONTHLY", "null"));
        assertThrows(
                IllegalArgumentException.class, () -> FullManifest.load(store, "b", PREFIX, "1", "2"));
    }

    @Test
    void loadRejectsPredecessor() {
        putManifest(manifest("FULL", "\"previous-release\""));
        assertThrows(
                IllegalArgumentException.class, () -> FullManifest.load(store, "b", PREFIX, "1", "2"));
    }

    @Test
    void loadRejectsMismatchedPackageOrVersion() {
        putManifest(manifest("FULL", "null"));
        assertThrows(
                IllegalArgumentException.class, () -> FullManifest.load(store, "b", PREFIX, "9", "2"));
        assertThrows(
                IllegalArgumentException.class, () -> FullManifest.load(store, "b", PREFIX, "1", "9"));
    }

    @Test
    void loadRequiresPackageAndVersion() {
        putManifest("{\"versionId\":\"2\"}");
        assertThrows(
                IllegalArgumentException.class, () -> FullManifest.load(store, "b", PREFIX, "1", "2"));
        putManifest("{\"dataPackageId\":\"1\"}");
        assertThrows(
                IllegalArgumentException.class, () -> FullManifest.load(store, "b", PREFIX, "1", "2"));
    }

    @Test
    void derivesRequiredKeysIgnoringMetadata() throws Exception {
        assertEquals(
                Set.of(ZIP, SUMMARY),
                FullManifest.requiredDownloadKeys(
                        json(manifest("MONTHLY", "\"previous-release\"")), PREFIX));
    }

    @Test
    void rejectsInvalidManifestDatasets() throws Exception {
        var noDatasets = json("{\"mode\":\"FULL\"}");
        var wrongZipName =
                json("{\"" + DATASET + "\":{\"summary\":{},\"zip\":{\"fileName\":\"wrong.zip\"}}}");
        var textDataset = json("{\"" + DATASET + "\":\"text\"}");
        assertThrows(
                IllegalArgumentException.class, () -> FullManifest.requiredDownloadKeys(noDatasets, PREFIX));
        assertThrows(
                IllegalArgumentException.class,
                () -> FullManifest.requiredDownloadKeys(wrongZipName, PREFIX));
        assertThrows(
                IllegalArgumentException.class,
                () -> FullManifest.requiredDownloadKeys(textDataset, PREFIX));
    }

    @Test
    void discoversRequiredFilesAndIgnoresExtractedOutputs() {
        fake.objects.put(ZIP, new byte[]{1});
        fake.objects.put(SUMMARY, new byte[]{1});
        fake.objects.put(DOWNLOADS + DATASET + "/" + DATASET + ".csv", new byte[]{1});
        fake.objects.put(DOWNLOADS + DATASET + "/" + DATASET + "_orderSummary.json", new byte[]{1});
        var files = InputFile.discover(store, "b", PREFIX, Set.of(ZIP, SUMMARY));
        assertEquals(
                List.of(InputFile.ORDER_SUMMARY, InputFile.ZIP),
                files.stream().map(InputFile::type).sorted().toList());
    }

    @Test
    void discoverWaitsForMissingFiles() {
        fake.objects.put(ZIP, new byte[]{1});
        assertNull(InputFile.discover(store, "b", PREFIX, Set.of(ZIP, SUMMARY)));
    }

    @Test
    void discoverRejectsUnexpectedObjects() {
        var required = Set.of(ZIP, SUMMARY);
        for (String key : List.of(
                DOWNLOADS + "notes.txt",
                DOWNLOADS + "a/b/c.bin",
                DOWNLOADS + "add_gb_builtaddress.zip",
                DOWNLOADS + "stray.csv")) {
            fake.objects.clear();
            fake.objects.put(key, new byte[]{1});
            assertThrows(
                    RuntimeException.class,
                    () -> InputFile.discover(store, "b", PREFIX, required),
                    key);
        }
    }

    @Test
    void readsValidPendingAndUnpackedState() throws Exception {
        String unpackedZip =
                entry(
                        "ZIP",
                        "UNPACKED",
                        "[\"" + DOWNLOADS + DATASET + "/" + DATASET + ".csv\"]",
                        ",\"skipped\":[],\"members\":{}");
        String unpackedSummary = entry("ORDER_SUMMARY", "UNPACKED", "[\"x\"]", "");
        assertEquals(
                2, InputFile.fromState(json(state(PENDING_ZIP, PENDING_SUMMARY, false)), PREFIX).size());
        assertEquals(
                2, InputFile.fromState(json(state(unpackedZip, unpackedSummary, true)), PREFIX).size());
    }

    @Test
    void rejectsInvalidState() throws Exception {
        for (String zipEntry : List.of(
                entry("ZIP", "UNPACKED", "[]", ""),
                entry("ZIP", "UNPACKED", "[\"other.csv\"]", ""),
                entry("ZIP", "UNPACKED", "[\"" + DOWNLOADS + DATASET + ".csv\"]", ""),
                entry("ZIP", "WAT", "[]", ""),
                entry("ZIP", "PENDING", "{}", ""),
                entry("ZIP", "PENDING", "[]", ",\"skipped\":{}"),
                entry("ZIP", "PENDING", "[]", ",\"members\":[]"),
                entry("TAR", "PENDING", "[]", ""))) {
            var state = json(state(zipEntry, PENDING_SUMMARY, false));
            assertThrows(IllegalArgumentException.class, () -> InputFile.fromState(state, PREFIX), zipEntry);
        }
        var noFiles = json("{\"files\":{}}");
        var completeWithPendingFiles = json(state(PENDING_ZIP, PENDING_SUMMARY, true));
        var foreignSummary =
                json(state(PENDING_ZIP, PENDING_SUMMARY, false).replace(SUMMARY, DOWNLOADS + "x"));
        assertThrows(IllegalArgumentException.class, () -> InputFile.fromState(noFiles, PREFIX));
        assertThrows(
                IllegalArgumentException.class,
                () -> InputFile.fromState(completeWithPendingFiles, PREFIX));
        assertThrows(IllegalArgumentException.class, () -> InputFile.fromState(foreignSummary, PREFIX));
    }
}
