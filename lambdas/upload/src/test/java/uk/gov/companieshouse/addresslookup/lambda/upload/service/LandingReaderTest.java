package uk.gov.companieshouse.addresslookup.lambda.upload.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.ReleaseStore;
import uk.gov.companieshouse.addresslookup.lambda.shared.testsupport.FakeS3;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.addresslookup.lambda.upload.config.UploadProperties;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.DatasetCatalog;

final class LandingReaderTest {
    private static final String PACKAGE_ID = "26088";
    private static final String BUCKET = "landing-bucket";

    /** The day before the target of every release put by {@link #putRelease}. */
    private static final LocalDate LAST_APPLIED = LocalDate.of(2026, 11, 30);

    private FakeS3 fake;
    private LandingReader reader;

    @BeforeEach
    void setUp() {
        fake = new FakeS3();
        var properties =
                new UploadProperties(BUCKET, PACKAGE_ID, "eu-west-2", "/db/creds", 500_000, 120, 500);
        reader = new LandingReader(fake.client(), properties);
    }

    @Test
    void discoversReadyReleaseWithPinnedCsvVersions() throws IOException {
        putRelease("v1");
        var releases = reader.discover(LAST_APPLIED);
        assertEquals(1, releases.size());
        var release = releases.getFirst();
        assertTrue(release.ready());
        assertEquals(uuidFor("v1"), release.releaseId());
        assertEquals(Dataset.values().length, release.csvVersions().size());
    }

    @Test
    void neverListsOrGetsOutsideTheCouPrefix() throws IOException {
        putRelease("v1");
        // A monthly_full package and control state that must never be touched.
        fake.objects.put("landing/monthly_full/" + PACKAGE_ID + "/v9/manifest/unpack_state.json", bytes("{}"));
        fake.objects.put("landing/monthly_full/" + PACKAGE_ID + "/v9/downloads/x/x.csv", bytes("x"));
        fake.objects.put("control/cursors/" + PACKAGE_ID + ".json", bytes("{}"));

        reader.discover(LAST_APPLIED);

        assertTrue(
                fake.reads.stream().noneMatch(read -> read.contains("monthly_full")),
                "Upload listed or read a monthly_full object: " + fake.reads);
        assertTrue(
                fake.reads.stream().noneMatch(read -> read.contains("control/")),
                "Upload read control state: " + fake.reads);
        assertTrue(fake.reads.stream().allMatch(read -> !read.startsWith("get")
                || read.contains("daily_cou")));
    }

    @Test
    void untaggedManifestIsNotUsed() throws IOException {
        putRelease("v1");
        fake.scanStatus.remove(manifestKey("v1"));
        var release = reader.discover(LAST_APPLIED).getFirst();
        assertFalse(release.ready());
        assertEquals("manifest not certified", release.notReadyDetail());
    }

    @Test
    void threatTaggedCsvIsNotUsed() throws IOException {
        putRelease("v1");
        fake.scanStatus.put(csvKey("v1", Dataset.ADD_GB_BUILTADDRESS), "THREAT_DETECTED");
        var release = reader.discover(LAST_APPLIED).getFirst();
        assertFalse(release.ready());
        assertTrue(release.notReadyDetail().contains("not certified"));
    }

    @Test
    void incompleteUnpackWaits() throws IOException {
        putRelease("v1");
        fake.objects.put(unpackKey("v1"), bytes("{\"complete\": false}"));
        var release = reader.discover(LAST_APPLIED).getFirst();
        assertFalse(release.ready());
        assertEquals("unpack incomplete", release.notReadyDetail());
    }

    @Test
    void missingUnpackStateWaits() throws IOException {
        putRelease("v1");
        fake.objects.remove(unpackKey("v1"));
        fake.headErrorStatusByKey.put(unpackKey("v1"), 404);
        var release = reader.discover(LAST_APPLIED).getFirst();
        assertFalse(release.ready());
        assertEquals("unpack state missing", release.notReadyDetail());
    }

    @Test
    void untaggedUnpackStateIsNotUsed() throws IOException {
        putRelease("v1");
        fake.scanStatus.remove(unpackKey("v1"));
        var release = reader.discover(LAST_APPLIED).getFirst();
        assertFalse(release.ready());
        assertEquals("unpack state not certified", release.notReadyDetail());
    }

    @Test
    void unpackStateGetIsPinnedToItsCurrentVersion() throws IOException {
        putRelease("v1");
        fake.versions.put(unpackKey("v1"), "unpack-3");
        reader.discover(LAST_APPLIED);
        assertTrue(
                fake.reads.contains("get " + unpackKey("v1") + "@unpack-3"),
                "Unpack state was not read pinned to its version: " + fake.reads);
    }

    @Test
    void subTableCsvsInLandingAreNeverRead() throws IOException {
        putRelease("v1");
        var subTableKey =
                KeyLayout.extractedCsvKey(
                        newPackageVersion("v1"), Dataset.ADD_GB_BUILTADDRESS, "add_gb_builtaddress_classification.csv");
        fake.objects.put(subTableKey, bytes("uprn,classificationcode\n1,RD04\n"));
        fake.scanStatus.put(subTableKey, ReleaseStore.CLEAN);
        fake.versions.put(subTableKey, "v-v1");

        var release = reader.discover(LAST_APPLIED).getFirst();
        for (var dataset : Dataset.values())
            try (var in = reader.openMainCsv(release, dataset)) {
                in.readAllBytes();
            }

        assertTrue(release.ready());
        assertTrue(
                fake.reads.stream().noneMatch(read -> read.contains("classification")),
                "A sub-table CSV was read: " + fake.reads);
    }

    @Test
    void csvGetIsPinnedToTheDiscoveredVersion() throws IOException {
        putRelease("v1");
        var csvKey = csvKey("v1", Dataset.ADD_GB_BUILTADDRESS);
        fake.versions.put(csvKey, "version-7");
        var release = reader.discover(LAST_APPLIED).getFirst();
        assertEquals("version-7", release.csvVersions().get(Dataset.ADD_GB_BUILTADDRESS));

        try (var in = reader.openMainCsv(release, Dataset.ADD_GB_BUILTADDRESS)) {
            assertTrue(in.readAllBytes().length > 0);
        }
        assertTrue(
                fake.reads.contains("get " + csvKey + "@version-7"),
                "CSV was not read pinned to the discovered version: " + fake.reads);
    }

    @Test
    void missingManifestWaits() {
        putRelease("v1");
        // A 404 on HEAD means the manifest object does not exist yet: wait, apply nothing.
        fake.headErrorStatusByKey.put(manifestKey("v1"), 404);
        var release = reader.discover(LAST_APPLIED).getFirst();
        assertFalse(release.ready());
        assertEquals("manifest missing", release.notReadyDetail());
    }

    @Test
    void transientS3FailurePropagatesInsteadOfWaiting() {
        putRelease("v1");
        // Any non-404 S3 failure must surface as a Lambda error, never masquerade as "not ready".
        fake.headErrorStatus = 500;
        assertThrows(S3Exception.class, () -> reader.discover(LAST_APPLIED));
    }

    @Test
    void nonCouManifestIsRejected() throws IOException {
        putRelease("v1");
        fake.objects.put(
                manifestKey("v1"), bytes(manifestJson(uuidFor("v1"), "FULL").replace("\"COU\"", "\"FULL\"")));
        // Reported as a rejected candidate, so one bad directory cannot stop discovery of the rest.
        var release = reader.discover(LAST_APPLIED).getFirst();
        assertTrue(release.rejected());
        assertFalse(release.hasManifest());
        assertTrue(release.notReadyDetail().startsWith("manifest: "));
    }

    @Test
    void manifestWithAnUnparsableDateIsRejected() throws IOException {
        putRelease("v1");
        fake.objects.put(
                manifestKey("v1"),
                bytes(manifestJson(uuidFor("v1"), "COU").replace("\"target\":\"2026-12-01\"", "\"target\":\"soon\"")));
        var release = reader.discover(LAST_APPLIED).getFirst();
        assertTrue(release.rejected());
        assertTrue(release.notReadyDetail().startsWith("manifest: "));
    }

    @Test
    void manifestThatIsNotJsonIsRejected() throws IOException {
        putRelease("v1");
        fake.objects.put(manifestKey("v1"), bytes("{not json"));
        assertTrue(reader.discover(LAST_APPLIED).getFirst().rejected());
    }

    @Test
    void unreadableUnpackStateWaits() throws IOException {
        putRelease("v1");
        fake.objects.put(unpackKey("v1"), bytes("{not json"));
        var release = reader.discover(LAST_APPLIED).getFirst();
        assertFalse(release.rejected());
        assertEquals("unpack state unreadable", release.notReadyDetail());
    }

    @Test
    void extractionFinishingLaterDoesNotChangeWhenAVersionLanded() throws IOException {
        putRelease("v1");
        var downloaded = Instant.parse("2026-12-01T06:00:00Z");
        var extracted = Instant.parse("2026-12-01T07:00:00Z");
        fake.lastModified.put(manifestKey("v1"), downloaded);
        fake.lastModified.put(unpackKey("v1"), extracted);
        assertEquals(downloaded, reader.discover(LAST_APPLIED).getFirst().landedAt());
    }

    @Test
    void csvsOfAnAlreadyPassedTargetAreNotChecked() throws IOException {
        putRelease("v1");
        var landed = Instant.parse("2026-12-01T07:00:00Z");
        fake.lastModified.put(manifestKey("v1"), landed);
        fake.reads.clear();

        var release = reader.discover(LocalDate.of(2026, 12, 1)).getFirst();

        assertFalse(release.ready());
        assertEquals(uuidFor("v1"), release.releaseId());
        assertEquals(landed, release.landedAt());
        assertTrue(
                fake.reads.stream().noneMatch(read -> read.contains(".csv")),
                "A CSV of an applied release was checked: " + fake.reads);
    }

    private void putRelease(String versionId) {
        var unpackKey = unpackKey(versionId);
        var manifestKey = manifestKey(versionId);
        fake.objects.put(unpackKey, bytes("{\"complete\": true}"));
        fake.scanStatus.put(unpackKey, ReleaseStore.CLEAN);
        fake.objects.put(manifestKey, bytes(manifestJson(uuidFor(versionId), "COU")));
        fake.scanStatus.put(manifestKey, ReleaseStore.CLEAN);
        for (var dataset : Dataset.values()) {
            var csvKey = csvKey(versionId, dataset);
            fake.objects.put(csvKey, bytes(TABLE_HEADER + "\n"));
            fake.scanStatus.put(csvKey, ReleaseStore.CLEAN);
        }
        fake.versions.put(unpackKey, "v-" + versionId);
        fake.versions.put(manifestKey, "v-" + versionId);
        for (var dataset : Dataset.values())
            fake.versions.put(csvKey(versionId, dataset), "v-" + versionId);
    }

    private static final String TABLE_HEADER =
            DatasetCatalog.table(Dataset.ADD_GB_ROYALMAILADDRESS).header();

    private static String manifestJson(String releaseId, String mode) {
        var summaries = new StringBuilder();
        for (var dataset : Dataset.values()) {
            if (!summaries.isEmpty())
                summaries.append(',');
            summaries.append(quote(dataset.datasetName()))
                    .append(
                            ":{\"summary\":{\"featureName\":\""
                                    + dataset.datasetName().replace('_', '-')
                                    + "\",\"crs\":\"http://www.opengis.net/def/crs/EPSG/0/27700\","
                                    + "\"schemaVersion\":\""
                                    + DatasetCatalog.table(dataset).version()
                                    + "\",\"validFromDate\":\"2026-11-30\","
                                    + "\"validToDate\":\"2026-12-01\",\"recordCount\":0}}");
        }
        return "{\"mode\":\""
                + mode
                + "\",\"releaseId\":\""
                + releaseId
                + "\",\"target\":\"2026-12-01\",\"dataPackageId\":\""
                + PACKAGE_ID
                + "\",\"versionId\":\"v1\","
                + summaries.toString()
                + "}";
    }

    private static String uuidFor(String versionId) {
        return UUID.nameUUIDFromBytes(versionId.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static KeyLayout.PackageVersion newPackageVersion(String versionId) {
        return new KeyLayout.PackageVersion(KeyLayout.Feed.DAILY_COU, PACKAGE_ID, versionId);
    }

    private static String unpackKey(String versionId) {
        return KeyLayout.unpackStateKey(newPackageVersion(versionId));
    }

    private static String manifestKey(String versionId) {
        return KeyLayout.dataPackageManifestKey(newPackageVersion(versionId));
    }

    private static String csvKey(String versionId, Dataset dataset) {
        return KeyLayout.extractedCsvKey(
                newPackageVersion(versionId), dataset, dataset.datasetName() + ".csv");
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String quote(String value) {
        return "\"" + value + "\"";
    }
}
