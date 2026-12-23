package uk.gov.companieshouse.addresslookup.lambda.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.FULL_TARGET;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.PACKAGE_ID;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.UPLOAD_PASSWORD;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.UPLOAD_USER;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.admin;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.assertRow;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.count;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.jdbcUrl;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.row;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.seedFull;

import com.amazonaws.services.lambda.runtime.Context;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;
import software.amazon.awssdk.services.ssm.model.GetParameterResponse;
import software.amazon.awssdk.services.ssm.model.Parameter;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.ReleaseStore;
import uk.gov.companieshouse.addresslookup.lambda.shared.testsupport.FakeS3;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.addresslookup.lambda.upload.config.UploadProperties;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.UploadService;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.DatasetCatalog;

/**
 * Drives {@link UploadService} end to end: COU objects in a fake Landing bucket, the real migrations
 * on PostGIS, and the {@code als_upload} login read from a stubbed SSM parameter.
 */
class UploadServiceIT {
    private static final String BUCKET = "landing-bucket";
    private static final String CREDENTIALS_PARAMETER = "/address-lookup/upload/db";
    private static final Dataset BUILT = Dataset.ADD_GB_BUILTADDRESS;

    private final FakeS3 fake = new FakeS3();
    private final Context context = mock(Context.class);
    private UploadService service;

    @BeforeEach
    void setUp() throws Exception {
        UploadItSupport.resetData();
        var ssm = mock(SsmClient.class);
        String credentials =
                "{\"jdbcUrl\":\"" + withSslRequired(jdbcUrl()) + "\",\"username\":\"" + UPLOAD_USER + "\",\"password\":\""
                        + UPLOAD_PASSWORD + "\"}";
        when(ssm.getParameter(ArgumentMatchers.<Consumer<GetParameterRequest.Builder>>any()))
                .thenReturn(
                        GetParameterResponse.builder()
                                .parameter(Parameter.builder().value(credentials).build())
                                .build());
        when(context.getRemainingTimeInMillis()).thenReturn(600_000);
        var properties =
                new UploadProperties(BUCKET, PACKAGE_ID, "eu-west-2", CREDENTIALS_PARAMETER, 500_000, 120, 500);
        service = new UploadService(properties, fake.client(), ssm);
    }

    @Test
    void couWhosePredecessorIsNotReadyWaitsThenBothApplyInOrder() throws Exception {
        seedFull(List.of(1L));
        putCou("v1", FULL_TARGET.plusDays(1), FULL_TARGET, row(BUILT, 2L, "New"));
        putCou("v2", FULL_TARGET.plusDays(2), FULL_TARGET.plusDays(1), row(BUILT, 3L, "New"));
        fake.objects.put(unpackKey("v1"), bytes("{\"complete\": false}"));

        UploadResult waiting = service.run(context);

        assertEquals(UploadResult.Status.WAITING, waiting.status());
        try (Connection connection = admin()) {
            assertEquals(0, count(connection, "os_data.release_history", "mode = 'COU'"));
            assertEquals(1, count(connection, "os_data.add_gb_builtaddress"));
        }

        fake.objects.put(unpackKey("v1"), bytes("{\"complete\": true}"));
        UploadResult applied = service.run(context);

        assertEquals(UploadResult.Status.APPLIED, applied.status());
        assertEquals(2, applied.applied());
        try (Connection connection = admin()) {
            assertRow(
                    connection,
                    "os_data.release_history",
                    "release_id = '" + releaseId("v2") + "'",
                    "previous = '" + releaseId("v1") + "'");
            assertEquals(3, count(connection, "os_data.add_gb_builtaddress"));
        }
    }

    @Test
    void continuityGapAppliesNothingAndNeedsAttention() throws Exception {
        seedFull(List.of(1L));
        // validFromDate 2026-12-01 does not continue the FULL's target of 2026-11-30.
        putCou("v1", FULL_TARGET.plusDays(2), FULL_TARGET.plusDays(1), row(BUILT, 2L, "New"));

        UploadResult result = service.run(context);

        assertEquals(UploadResult.Status.NEEDS_ATTENTION, result.status());
        assertEquals(ReasonCode.COU_CONTINUITY_GAP, result.reason());
        assertNothingApplied(1);
    }

    /**
     * NOT IN THE SPEC YET: the 24-hour limit was agreed on 2026-12-22, after the ALS-155 spec was
     * written. The spec only says that a gap raises COU_CONTINUITY_GAP.
     */
    @Test
    void anUnreadableVersionHidesAContinuityGapForNoMoreThan24Hours() throws Exception {
        seedFull(List.of(1L));
        putCou("v1", FULL_TARGET.plusDays(2), FULL_TARGET.plusDays(1), row(BUILT, 2L, "New"));
        put(unpackKey("v0"), "{\"complete\": false}");

        fake.lastModified.put(unpackKey("v0"), Instant.now().minus(Duration.ofHours(23)));
        UploadResult waiting = service.run(context);

        assertEquals(UploadResult.Status.WAITING, waiting.status());
        assertNothingApplied(1);

        fake.lastModified.put(unpackKey("v0"), Instant.now().minus(Duration.ofHours(25)));
        UploadResult gap = service.run(context);

        assertEquals(UploadResult.Status.NEEDS_ATTENTION, gap.status());
        assertEquals(ReasonCode.COU_CONTINUITY_GAP, gap.reason());
        assertNothingApplied(1);
    }

    @Test
    void withNoFullLoadedNothingIsAppliedAndNeedsAttention() throws Exception {
        putCou("v1", FULL_TARGET.plusDays(1), FULL_TARGET, row(BUILT, 2L, "New"));

        UploadResult result = service.run(context);

        assertEquals(UploadResult.Status.NEEDS_ATTENTION, result.status());
        assertEquals(ReasonCode.NO_FULL_LOADED, result.reason());
        assertNothingApplied(0);
    }

    @Test
    void withAnActivePrimaryKeyMissingNothingIsAppliedAndNeedsAttention() throws Exception {
        seedFull(List.of(1L));
        dropPrimaryKey("os_data.add_gb_builtaddress");
        putCou("v1", FULL_TARGET.plusDays(1), FULL_TARGET, row(BUILT, 2L, "New"));

        UploadResult result = service.run(context);

        assertEquals(UploadResult.Status.NEEDS_ATTENTION, result.status());
        assertEquals(ReasonCode.ACTIVE_KEYS_MISSING, result.reason());
        assertNothingApplied(1);
    }

    private static void assertNothingApplied(long builtRows) throws Exception {
        try (Connection connection = admin()) {
            assertEquals(0, count(connection, "os_data.release_history", "mode = 'COU'"));
            assertEquals(0, count(connection, "os_stage.data_package_manifest"));
            assertEquals(0, count(connection, "os_stage.import_ledger"));
            assertEquals(builtRows, count(connection, "os_data.add_gb_builtaddress"));
        }
    }

    private static void dropPrimaryKey(String table) throws Exception {
        try (Connection connection = admin(); Statement statement = connection.createStatement()) {
            String name;
            try (ResultSet rows =
                    statement.executeQuery(
                            "SELECT conname FROM pg_constraint WHERE contype = 'p' AND conrelid = '"
                                    + table + "'::regclass")) {
                rows.next();
                name = rows.getString(1);
            }
            statement.execute("ALTER TABLE " + table + " DROP CONSTRAINT " + name);
        }
    }

    /**
     * Puts one unpacked, GuardDuty-clean COU version in Landing: the unpack state, the manifest and a
     * main CSV per dataset ({@code builtCsv} for built addresses, header-only for the rest), with each
     * dataset's recordCount equal to its CSV's data rows.
     */
    private void putCou(String versionId, LocalDate target, LocalDate validFrom, String builtCsv) {
        var summaries = new StringBuilder();
        for (Dataset dataset : Dataset.values()) {
            String csv = dataset == BUILT ? builtCsv : DatasetCatalog.table(dataset).header() + "\n";
            put(csvKey(versionId, dataset), csv);
            if (!summaries.isEmpty())
                summaries.append(',');
            summaries.append(
                    "\"%s\":{\"summary\":{\"featureName\":\"%s\",\"crs\":\"http://www.opengis.net/def/crs/EPSG/0/27700\","
                            .formatted(dataset.datasetName(), dataset.datasetName().replace('_', '-'))
                            + "\"schemaVersion\":\"%s\",\"validFromDate\":\"%s\",\"validToDate\":\"%s\",\"recordCount\":%d}}"
                                    .formatted(
                                            DatasetCatalog.table(dataset).version(),
                                            validFrom,
                                            target,
                                            csv.split("\n").length - 1));
        }
        put(unpackKey(versionId), "{\"complete\": true}");
        put(
                KeyLayout.dataPackageManifestKey(version(versionId)),
                "{\"mode\":\"COU\",\"releaseId\":\"%s\",\"target\":\"%s\",\"dataPackageId\":\"%s\",\"versionId\":\"%s\",%s}"
                        .formatted(releaseId(versionId), target, PACKAGE_ID, versionId, summaries));
    }

    private void put(String key, String content) {
        fake.objects.put(key, bytes(content));
        fake.scanStatus.put(key, ReleaseStore.CLEAN);
        fake.versions.put(key, "s3-" + key.hashCode());
    }

    private static String withSslRequired(String jdbcUrl) {
        return jdbcUrl + (jdbcUrl.contains("?") ? "&" : "?") + "sslmode=require";
    }

    private static String releaseId(String versionId) {
        return UUID.nameUUIDFromBytes(versionId.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static KeyLayout.PackageVersion version(String versionId) {
        return new KeyLayout.PackageVersion(KeyLayout.Feed.DAILY_COU, PACKAGE_ID, versionId);
    }

    private static String unpackKey(String versionId) {
        return KeyLayout.unpackStateKey(version(versionId));
    }

    private static String csvKey(String versionId, Dataset dataset) {
        return KeyLayout.extractedCsvKey(version(versionId), dataset, dataset.datasetName() + ".csv");
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
