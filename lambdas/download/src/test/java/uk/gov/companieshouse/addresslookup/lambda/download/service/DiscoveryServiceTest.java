package uk.gov.companieshouse.addresslookup.lambda.download.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;
import static uk.gov.companieshouse.addresslookup.lambda.test.utils.TestUtils.jsonFileToJsonNode;
import static uk.gov.companieshouse.addresslookup.lambda.test.utils.TestUtils.jsonFileToObject;
import static uk.gov.companieshouse.addresslookup.lambda.test.utils.TestUtils.readFileFromClasspath;
import static uk.gov.companieshouse.release.model.DetailType.DOWNLOAD;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatcher;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.download.NeedsAttentionException;
import uk.gov.companieshouse.addresslookup.lambda.download.model.VersionCursor;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.AcquisitionProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.Commands;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.PermanentFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.TransientFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsClient;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsHttpStatusException;
import uk.gov.companieshouse.addresslookup.lambda.test.utils.TestUtils;
import uk.gov.companieshouse.release.model.DatasetDefault;
import uk.gov.companieshouse.release.model.OrderSummary;
import uk.gov.companieshouse.release.model.PackageVersionData;
import uk.gov.companieshouse.release.model.ReleaseJson;
import uk.gov.companieshouse.release.model.ReleaseManifest;

@ExtendWith(MockitoExtension.class)
class DiscoveryServiceTest {

    private static final String COU_REQUEST_JSON =
            """
                            {"mode":"COU"}
                    """;

    private static final String FULL_REQUEST_JSON =
            """
                    {
                      "mode":"FULL",
                      "versions": {
                          "data_package": "20780",
                          "version_id": "130989"
                      }
                    }
                    """;

    private static final String TEST_CURSOR_JSON =
            """
                    {
                      "dataPackageId": "20780",
                      "lastProcessedVersionId": "150035",
                      "lastProcessedDate": "2026-10-05"
                    }
                    """;

    private static final String TEST_COU_UPDATE_CURSOR_JSON =
            """
                      {
                        "dataPackageId": "20780",
                        "lastProcessedVersionId": "150104",
                        "lastProcessedDate": "2026-10-06"
                      }
                    """;

    private static final String TEST_FULL_UPDATE_CURSOR_JSON =
            """
                      {
                        "dataPackageId": "20780",
                        "lastProcessedVersionId": "130989",
                        "lastProcessedDate": "2026-05-01"
                      }
                    """;

    private static final String CONTROL_BUCKET = "control-bucket",
            LANDING_BUCKET = "landing-bucket",
            CURSOR_KEY = "control/cursors/20780.json";

    private static final String TEST_RELEASE_ID = "12345678-1234-1234-1234-123456789abc";

    private static final String MONTHLY_FEED = "MONTHLY";
    private static final String OS_PACKAGE_ID = "20780";

    private static final String OS_URL_TEMPLATE =
            "https://api.os.uk/downloads/v1/dataPackages/{dataPackage}/versions/{version}";
    private static final String FULL_VERSION_URL =
            "https://api.os.uk/downloads/v1/dataPackages/20780/versions/130989";
    private static final String FULL_GB_ROYALMAIL_ORDER_SUMMARY_URL =
            FULL_VERSION_URL + "/downloads?fileName=add_gb_royalmailaddress_orderSummary.json";

    private DiscoveryService discoveryService;

    @Mock private S3Client s3Client;

    @Mock private OsClient osClient;

    @Mock private Commands commands;

    @Mock private AcquisitionProperties properties;

    @Mock private UUID testUUID;

    @BeforeEach
    void setUp() throws Exception{
        when(properties.datasets())
                .thenReturn(
                        List.of(
                                new DatasetDefault("add_gb_royalmailaddress", "2.0"),
                                new DatasetDefault("add_isl_royalmailaddress", "2.0")));
        when(properties.feed()).thenReturn(MONTHLY_FEED);
        when(properties.osPackageId()).thenReturn(OS_PACKAGE_ID);

        discoveryService = new DiscoveryService(s3Client, osClient, commands, properties, JSON);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void invalidSupplierZipSizeIsRejectedBeforePublishing(long sizeBytes) throws Exception {
        DiscoveryService service = serviceWithDatasets(
                List.of(new DatasetDefault("add_gb_royalmailaddress", "2.0")));
        JsonNode version = jsonFileToJsonNode(
                "OsData/Full/full-data-package-20780-version-130989-data.json", JSON);
        for (JsonNode download : version.path("downloads")) {
            if ("add_gb_royalmailaddress.zip".equals(download.path("fileName").asText())) {
                ((ObjectNode) download).put("size", sizeBytes);
            }
        }
        when(properties.osHttpURLTemplate()).thenReturn(OS_URL_TEMPLATE);
        when(osClient.json(FULL_VERSION_URL)).thenReturn(version);

        var failure = assertThrows(IllegalArgumentException.class,
                () -> service.discover(FULL_REQUEST_JSON));

        assertTrue(failure.getMessage().contains("INVALID_ZIP_SIZE"));
        verifyNoInteractions(s3Client, commands);
    }

    @Test
    void shouldThrowPermanentFailureForInvalidVersionCursor() throws Exception {
        when(properties.controlBucket()).thenReturn(CONTROL_BUCKET);
        when(s3Client.getObject(any(GetObjectRequest.class)))
                .thenAnswer(
                        call -> {
                            call.getArgument(0, GetObjectRequest.class)
                                            .key()
                                            .replace("control/cursors/", "")
                                            .replace(".json", "");
                            return TestUtils.createResponseInputStream(
                                    "INVALID JSON");
                        });

        PermanentFailureException exception = assertThrows(PermanentFailureException.class,
                () -> discoveryService.discover(COU_REQUEST_JSON));

        assertTrue(exception.getMessage().contains("Failed to parse Version Cursor"));
    }

    @Test
    void rejectsCursorForDifferentConfiguredPackage() throws Exception {
        when(properties.feed()).thenReturn("COU");
        when(properties.osPackageId()).thenReturn("20781");
        discoveryService = new DiscoveryService(s3Client, osClient, commands, properties, JSON);
        when(properties.controlBucket()).thenReturn(CONTROL_BUCKET);
        when(s3Client.getObject(any(GetObjectRequest.class)))
                .thenReturn(TestUtils.createResponseInputStream(TEST_CURSOR_JSON));

        PermanentFailureException exception =
                assertThrows(
                        PermanentFailureException.class,
                        () -> discoveryService.discover(COU_REQUEST_JSON));
        assertTrue(exception.getMessage().contains("Cursor package ID does not match configured package"));
        verifyNoInteractions(osClient);
    }

    @Test
    void shouldReturnReleaseIdForCOURequestValidDatasetAndSuccessfullySent() throws Exception {

        GetObjectRequest request =
                GetObjectRequest.builder().bucket(CONTROL_BUCKET).key(CURSOR_KEY).build();
        PutObjectRequest updateCursorRequest =
                PutObjectRequest.builder()
                        .bucket(CONTROL_BUCKET)
                        .key(CURSOR_KEY)
                        .contentType("application/json")
                        .build();
        PutObjectRequest saveManifestRequest =
                PutObjectRequest.builder()
                        .bucket(LANDING_BUCKET)
                        .key("landing/daily_cou/20780/150104/manifest/data_package_manifest.json")
                        .contentType("application/json")
                        .build();

        String expectedPlanKey = "landing/daily_cou/20780/150104/manifest/data_package_manifest.json";

        S3PutRequestBodyMatcher<VersionCursor> cursorUpdateMatcher =
                new S3PutRequestBodyMatcher<>(TEST_COU_UPDATE_CURSOR_JSON, VersionCursor.class);

        S3PutReleaseManifestRequestBodyMatcher manifestMatcher =
                new S3PutReleaseManifestRequestBodyMatcher(
                        ReleaseManifest.read(
                                JSON.readTree(
                                        readFileFromClasspath("output/output-manifest-COU.json"))));

        when(properties.controlBucket()).thenReturn(CONTROL_BUCKET);
        when(properties.landingBucket()).thenReturn(LANDING_BUCKET);
        when(properties.osHttpURLTemplate())
                .thenReturn(
                        "https://api.os.uk/downloads/v1/dataPackages/{dataPackage}/versions/{version}");

        when(testUUID.toString()).thenReturn(TEST_RELEASE_ID);

        when(s3Client.getObject(request))
                .thenReturn(TestUtils.createResponseInputStream(TEST_CURSOR_JSON));

        when(osClient.json("https://api.os.uk/downloads/v1/dataPackages/20780/versions/150035"))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/COU/previous-data-package-20780-version-150035-data.json",
                                JSON));

        when(osClient.json("https://api.os.uk/downloads/v1/dataPackages/20780/versions/150104"))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/COU/latest-data-package-20780-version-150104-data.json",
                                JSON));

        when(osClient.json(
                "https://api.os.uk/downloads/v1/dataPackages/20780/versions/150104/downloads?fileName=add_gb_royalmailaddress_orderSummary.json"))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/COU/add_gb_royalmailaddress_orderSummary.json", JSON));

        when(osClient.json(
                "https://api.os.uk/downloads/v1/dataPackages/20780/versions/150104/downloads?fileName=add_isl_royalmailaddress_orderSummary.json"))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/COU/add_isl_royalmailaddress_orderSummary.json", JSON));

        ReleaseManifest releaseManifest;
        try (MockedStatic<UUID> mockedUUID = mockStatic(UUID.class)) {
            mockedUUID.when(() -> UUID.nameUUIDFromBytes(any())).thenReturn(testUUID);
            mockedUUID.when(() -> UUID.fromString(anyString())).thenCallRealMethod();
            releaseManifest = discoveryService.discover(COU_REQUEST_JSON);
        }

        verify(s3Client).getObject(request);
        verify(s3Client).putObject(eq(updateCursorRequest), argThat(cursorUpdateMatcher));
        verify(s3Client).putObject(eq(saveManifestRequest), argThat(manifestMatcher));
        verifyOrderSummarySaved("landing/daily_cou/20780/150104", "add_gb_royalmailaddress");
        verifyOrderSummarySaved("landing/daily_cou/20780/150104", "add_isl_royalmailaddress");
        verify(osClient).json("https://api.os.uk/downloads/v1/dataPackages/20780/versions/150035");
        verify(osClient).json("https://api.os.uk/downloads/v1/dataPackages/20780/versions/150104");
        verify(osClient)
                .json(
                        "https://api.os.uk/downloads/v1/dataPackages/20780/versions/150104/downloads?fileName=add_gb_royalmailaddress_orderSummary.json");
        verify(osClient)
                .json(
                        "https://api.os.uk/downloads/v1/dataPackages/20780/versions/150104/downloads?fileName=add_isl_royalmailaddress_orderSummary.json");

        verify(commands).send(DOWNLOAD.name(), expectedPlanKey, "add_gb_royalmailaddress");
        verify(commands).send(DOWNLOAD.name(), expectedPlanKey, "add_isl_royalmailaddress");
        assertNotNull(releaseManifest);
        assertEquals(TEST_RELEASE_ID, releaseManifest.id().toString());
        assertEquals(471, releaseManifest.json().path("add_gb_royalmailaddress")
                .path("zip").path("size").asLong());
        assertEquals(473, releaseManifest.json().path("add_isl_royalmailaddress")
                .path("zip").path("size").asLong());
    }

    @Test
    void shouldReturnReleaseIdForFULLRequestValidDatasetAndSuccessfullySent() throws Exception {
        PutObjectRequest updateCursorRequest =
                PutObjectRequest.builder()
                        .bucket(CONTROL_BUCKET)
                        .key(CURSOR_KEY)
                        .contentType("application/json")
                        .build();
        PutObjectRequest saveManifestRequest =
                PutObjectRequest.builder()
                        .bucket(LANDING_BUCKET)
                        .key("landing/monthly_full/20780/130989/manifest/data_package_manifest.json")
                        .contentType("application/json")
                        .build();

        String expectedPlanKey = "landing/monthly_full/20780/130989/manifest/data_package_manifest.json";

        S3PutRequestBodyMatcher<VersionCursor> cursorUpdateMatcher =
                new S3PutRequestBodyMatcher<>(TEST_FULL_UPDATE_CURSOR_JSON, VersionCursor.class);

        S3PutReleaseManifestRequestBodyMatcher manifestMatcher =
                new S3PutReleaseManifestRequestBodyMatcher(
                        ReleaseManifest.read(
                                JSON.readTree(
                                        readFileFromClasspath(
                                                "output/output-manifest-Full.json"))));

        when(properties.controlBucket()).thenReturn(CONTROL_BUCKET);
        when(properties.landingBucket()).thenReturn(LANDING_BUCKET);
        when(properties.osHttpURLTemplate())
                .thenReturn(
                        "https://api.os.uk/downloads/v1/dataPackages/{dataPackage}/versions/{version}");

        when(testUUID.toString()).thenReturn(TEST_RELEASE_ID);

        when(osClient.json("https://api.os.uk/downloads/v1/dataPackages/20780/versions/130989"))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/Full/full-data-package-20780-version-130989-data.json",
                                JSON));

        when(osClient.json(
                "https://api.os.uk/downloads/v1/dataPackages/20780/versions/130989/downloads?fileName=add_gb_royalmailaddress_orderSummary.json"))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/Full/add_gb_royalmailaddress_orderSummary.json", JSON));

        when(osClient.json(
                "https://api.os.uk/downloads/v1/dataPackages/20780/versions/130989/downloads?fileName=add_isl_royalmailaddress_orderSummary.json"))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/Full/add_isl_royalmailaddress_orderSummary.json", JSON));

        ReleaseManifest releaseManifest;
        try (MockedStatic<UUID> mockedUUID = mockStatic(UUID.class)) {
            mockedUUID.when(() -> UUID.nameUUIDFromBytes(any())).thenReturn(testUUID);
            mockedUUID.when(() -> UUID.fromString(anyString())).thenCallRealMethod();
            releaseManifest =
                    discoveryService.discover(
                            Map.of(
                                    "mode",
                                    "FULL",
                                    "versions",
                                    Map.of("data_package", "20780", "version_id", "130989")));
        }

        verify(osClient).json("https://api.os.uk/downloads/v1/dataPackages/20780/versions/130989");
        verify(osClient)
                .json(
                        "https://api.os.uk/downloads/v1/dataPackages/20780/versions/130989/downloads?fileName=add_gb_royalmailaddress_orderSummary.json");
        verify(osClient)
                .json(
                        "https://api.os.uk/downloads/v1/dataPackages/20780/versions/130989/downloads?fileName=add_isl_royalmailaddress_orderSummary.json");

        verify(s3Client).putObject(eq(updateCursorRequest), argThat(cursorUpdateMatcher));
        verify(s3Client).putObject(eq(saveManifestRequest), argThat(manifestMatcher));
        verifyOrderSummarySaved("landing/monthly_full/20780/130989", "add_gb_royalmailaddress");
        verifyOrderSummarySaved("landing/monthly_full/20780/130989", "add_isl_royalmailaddress");

        verify(commands).send(DOWNLOAD.name(), expectedPlanKey, "add_gb_royalmailaddress");
        verify(commands).send(DOWNLOAD.name(), expectedPlanKey, "add_isl_royalmailaddress");
        assertNotNull(releaseManifest);
        assertEquals(TEST_RELEASE_ID, releaseManifest.id().toString());
        assertEquals(1512259626L, releaseManifest.json().path("add_gb_royalmailaddress")
                .path("zip").path("size").asLong());
        assertEquals(49131595L, releaseManifest.json().path("add_isl_royalmailaddress")
                .path("zip").path("size").asLong());
    }

    private void verifyOrderSummarySaved(String prefix, String dataset) {
        verify(s3Client).putObject(argThat(
                        (PutObjectRequest request) ->
                                request.bucket().equals(LANDING_BUCKET)
                                        && request.key()
                                        .equals(
                                                prefix
                                                        + "/downloads/"
                                                        + dataset
                                                        + "_orderSummary.json")
                                        && request.ifNoneMatch() == null),
                any(RequestBody.class));
    }

    @Test
    void shouldReturnNoCommonContiguousReleaseForCOURequestValidDatasetAndSuccessfullySent()
            throws Exception {

        GetObjectRequest request =
                GetObjectRequest.builder().bucket(CONTROL_BUCKET).key(CURSOR_KEY).build();

        when(properties.controlBucket()).thenReturn(CONTROL_BUCKET);
        when(properties.osHttpURLTemplate())
                .thenReturn(
                        "https://api.os.uk/downloads/v1/dataPackages/{dataPackage}/versions/{version}");

        when(s3Client.getObject(request))
                .thenReturn(TestUtils.createResponseInputStream(TEST_CURSOR_JSON));

        when(osClient.json("https://api.os.uk/downloads/v1/dataPackages/20780/versions/150035"))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/COU/previous-data-package-20780-version-150035-data.json",
                                JSON));

        when(osClient.json("https://api.os.uk/downloads/v1/dataPackages/20780/versions/150104"))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/COU/latest-data-package-20780-version-150104-data.json",
                                JSON));

        when(osClient.json(
                "https://api.os.uk/downloads/v1/dataPackages/20780/versions/150104/downloads?fileName=add_gb_royalmailaddress_orderSummary.json"))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/COU/add_gb_royalmailaddress_orderSummary_incorrect_target_date.json",
                                JSON));

        when(osClient.json(
                "https://api.os.uk/downloads/v1/dataPackages/20780/versions/150104/downloads?fileName=add_isl_royalmailaddress_orderSummary.json"))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/COU/add_isl_royalmailaddress_orderSummary.json", JSON));

        assertThrows(PermanentFailureException.class, () ->
                discoveryService.discover(COU_REQUEST_JSON));

        verify(s3Client).getObject(request);
        verify(osClient).json("https://api.os.uk/downloads/v1/dataPackages/20780/versions/150035");
        verify(osClient).json("https://api.os.uk/downloads/v1/dataPackages/20780/versions/150104");
        verify(osClient)
                .json(
                        "https://api.os.uk/downloads/v1/dataPackages/20780/versions/150104/downloads?fileName=add_gb_royalmailaddress_orderSummary.json");
        verify(osClient)
                .json(
                        "https://api.os.uk/downloads/v1/dataPackages/20780/versions/150104/downloads?fileName=add_isl_royalmailaddress_orderSummary.json");
    }

    @Test
    void shouldReturnNoCommonContiguousReleaseForFULLRequestDifferentToDates() throws Exception {

        when(osClient.json("https://api.os.uk/downloads/v1/dataPackages/20780/versions/130989"))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/Full/full-data-package-20780-version-130989-data.json",
                                JSON));

        when(osClient.json(
                "https://api.os.uk/downloads/v1/dataPackages/20780/versions/130989/downloads?fileName=add_gb_royalmailaddress_orderSummary.json"))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/Full/add_gb_royalmailaddress_orderSummary_incorrect_target_date.json",
                                JSON));

        when(osClient.json(
                "https://api.os.uk/downloads/v1/dataPackages/20780/versions/130989/downloads?fileName=add_isl_royalmailaddress_orderSummary.json"))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/Full/add_isl_royalmailaddress_orderSummary.json", JSON));
        when(properties.osHttpURLTemplate())
                .thenReturn(
                        "https://api.os.uk/downloads/v1/dataPackages/{dataPackage}/versions/{version}");

        assertThrows(PermanentFailureException.class, () ->
                discoveryService.discover(FULL_REQUEST_JSON));

        verify(osClient).json("https://api.os.uk/downloads/v1/dataPackages/20780/versions/130989");
        verify(osClient)
                .json(
                        "https://api.os.uk/downloads/v1/dataPackages/20780/versions/130989/downloads?fileName=add_gb_royalmailaddress_orderSummary.json");
        verify(osClient)
                .json(
                        "https://api.os.uk/downloads/v1/dataPackages/20780/versions/130989/downloads?fileName=add_isl_royalmailaddress_orderSummary.json");
    }

    @Test
    void unsupportedSchemaVersionNeedsAttention() throws Exception {
        DiscoveryService service =
                serviceWithDatasets(List.of(new DatasetDefault("add_gb_royalmailaddress", "3.0")));
        stubFullVersionData();
        when(osClient.json(FULL_GB_ROYALMAIL_ORDER_SUMMARY_URL))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/Full/add_gb_royalmailaddress_orderSummary.json", JSON));

        NeedsAttentionException failure =
                assertThrows(
                        NeedsAttentionException.class, () -> service.discover(FULL_REQUEST_JSON));

        assertEquals(NeedsAttentionException.UNSUPPORTED_SCHEMA_VERSION, failure.reasonCode());
        assertEquals("add_gb_royalmailaddress_orderSummary.json", failure.fileName());
        verifyNoInteractions(s3Client, commands);
    }

    @Test
    void versionMissingADatasetNeedsAttention() throws Exception {
        DiscoveryService service =
                serviceWithDatasets(
                        List.of(
                                new DatasetDefault("add_gb_royalmailaddress", "2.0"),
                                new DatasetDefault("add_gb_unknownaddress", "2.0")));
        stubFullVersionData();

        NeedsAttentionException failure =
                assertThrows(
                        NeedsAttentionException.class, () -> service.discover(FULL_REQUEST_JSON));

        assertEquals(NeedsAttentionException.DATASET_MISSING, failure.reasonCode());
        assertEquals("add_gb_unknownaddress.zip", failure.fileName());
        verifyNoInteractions(s3Client, commands);
    }

    @ParameterizedTest
    @CsvSource({"401, OS_ACCESS_DENIED", "403, OS_ACCESS_DENIED", "404, OS_FILE_NOT_FOUND"})
    void osStatusOnListedOrderSummaryNeedsAttention(int statusCode, String expectedReasonCode)
            throws Exception {
        DiscoveryService service =
                serviceWithDatasets(List.of(new DatasetDefault("add_gb_royalmailaddress", "2.0")));
        stubFullVersionData();
        when(osClient.json(FULL_GB_ROYALMAIL_ORDER_SUMMARY_URL))
                .thenThrow(new OsHttpStatusException(statusCode));

        NeedsAttentionException failure =
                assertThrows(
                        NeedsAttentionException.class, () -> service.discover(FULL_REQUEST_JSON));

        assertEquals(expectedReasonCode, failure.reasonCode());
        assertEquals("add_gb_royalmailaddress_orderSummary.json", failure.fileName());
        verifyNoInteractions(s3Client, commands);
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403})
    void accessDeniedOnVersionNeedsAttention(int statusCode) throws Exception {
        when(properties.osHttpURLTemplate()).thenReturn(OS_URL_TEMPLATE);
        when(osClient.json(FULL_VERSION_URL)).thenThrow(new OsHttpStatusException(statusCode));

        NeedsAttentionException failure =
                assertThrows(
                        NeedsAttentionException.class,
                        () -> discoveryService.discover(FULL_REQUEST_JSON));

        assertEquals(NeedsAttentionException.OS_ACCESS_DENIED, failure.reasonCode());
        assertNull(failure.fileName());
    }

    @Test
    void notFoundOnVersionIsNotAListedFileAndStaysTransient() throws Exception {
        when(properties.osHttpURLTemplate()).thenReturn(OS_URL_TEMPLATE);
        when(osClient.json(FULL_VERSION_URL)).thenThrow(new OsHttpStatusException(404));

        assertThrows(
                TransientFailureException.class,
                () -> discoveryService.discover(FULL_REQUEST_JSON));
    }

    private DiscoveryService serviceWithDatasets(List<DatasetDefault> datasetDefaults) {
        when(properties.datasets()).thenReturn(datasetDefaults);
        return new DiscoveryService(s3Client, osClient, commands, properties, JSON);
    }

    private void stubFullVersionData() throws Exception {
        when(properties.osHttpURLTemplate()).thenReturn(OS_URL_TEMPLATE);
        when(osClient.json(FULL_VERSION_URL))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/Full/full-data-package-20780-version-130989-data.json",
                                JSON));
    }

    @Test
    void shouldThrowExceptionInvalidMode() {
        try {
            discoveryService.discover("{\"mode\":\"FRED\"}");
            fail("Should have thrown an exception");
        } catch (Throwable throwable) {
            assertEquals("Unknown mode", throwable.getMessage());
        }
    }

    @Test
    void shouldThrowExceptionForCOUWithNoCursor() {

        when(properties.controlBucket()).thenReturn(CONTROL_BUCKET);

        PermanentFailureException exception = assertThrows(PermanentFailureException.class, () ->
                    discoveryService.discover(COU_REQUEST_JSON));
       assertTrue(exception.getMessage().contains("The active.json Cursor file could not be found in the S3 bucket."));
        verify(s3Client)
                    .getObject(
                            GetObjectRequest.builder()
                                    .bucket(CONTROL_BUCKET)
                                    .key(CURSOR_KEY)
                                    .build());
    }

    @Test
    void shouldThrowExceptionForFULLWithMissingDataPackageParameter() {

        try {
            discoveryService.discover(
                    """
                            {
                              "mode":"FULL",
                              "versions": {
                                  "version_id": "130989"
                              }
                            }
                            """);
            fail("Should have thrown an exception");
        } catch (Throwable throwable) {
            assertEquals("Missing data_package", throwable.getMessage());
        }
    }

    @Test
    void shouldThrowExceptionForFULLWithMissingVersionIdParameter() {
        try {
            discoveryService.discover(
                    """
                            {
                              "mode":"FULL",
                              "versions": {
                                  "data_package": "130989"
                              }
                            }
                            """);
            fail("Should have thrown an exception");
        } catch (Throwable throwable) {
            assertEquals("Missing version_id", throwable.getMessage());
        }
    }

    @Test
    void shouldThrowExceptionForFULLWithMissingVersionsParameter() {
        try {
            discoveryService.discover(
                    """
                            {
                              "mode":"FULL"
                            }
                            """);
            fail("Should have thrown an exception");
        } catch (Throwable throwable) {
            assertEquals(
                    "versions node missing from request for FULL mode", throwable.getMessage());
        }
    }

    @Test
    void shouldThrowExceptionNoPackageVersionDataReturnedFromOS() throws Exception {

        GetObjectRequest request =
                GetObjectRequest.builder().bucket(CONTROL_BUCKET).key(CURSOR_KEY).build();

        when(properties.controlBucket()).thenReturn(CONTROL_BUCKET);

        when(properties.osHttpURLTemplate())
                .thenReturn(
                        "https://api.os.uk/downloads/v1/dataPackages/{dataPackage}/versions/{version}");

        when(s3Client.getObject(request))
                .thenReturn(TestUtils.createResponseInputStream(TEST_CURSOR_JSON));

        when(osClient.json("https://api.os.uk/downloads/v1/dataPackages/20780/versions/150035"))
                .thenReturn(
                        jsonFileToJsonNode(
                                "OsData/COU/previous-data-package-20780-version-150035-data.json",
                                JSON));

        PermanentFailureException exception = assertThrows(PermanentFailureException.class, () ->
                discoveryService.discover(COU_REQUEST_JSON));

        assertTrue(exception.getMessage().contains("No Package Version Data for"
                + " [https://api.os.uk/downloads/v1/dataPackages/20780/versions/150104]"));

        verify(s3Client).getObject(request);
        verify(osClient).json("https://api.os.uk/downloads/v1/dataPackages/20780/versions/150035");
        verify(osClient).json("https://api.os.uk/downloads/v1/dataPackages/20780/versions/150104");
    }

    @Test
    void testModel() throws Exception {

        PackageVersionData packageVersionData =
                jsonFileToObject(
                        "OsData/COU/previous-data-package-20780-version-150035-data.json",
                        PackageVersionData.class,
                        JSON);

        assertNotNull(packageVersionData);

        OrderSummary orderSummary =
                jsonFileToObject(
                        "OsData/COU/add_gb_builtaddress_orderSummary.json",
                        OrderSummary.class,
                        JSON);

        assertNotNull(orderSummary);

        VersionCursor cursor = JSON.readValue(TEST_CURSOR_JSON, VersionCursor.class);
        assertNotNull(cursor);
    }

    @Test
    void testCOUManifestCreation() throws Exception {
        ReleaseJson.MAPPER.registerModule(new JavaTimeModule());
        ReleaseManifest manifest =
                ReleaseManifest.read(jsonFileToJsonNode("output/output-manifest-COU.json", JSON));

        assertNotNull(manifest);
    }

    @Test
    void testFullManifestCreation() throws Exception {
        ReleaseJson.MAPPER.registerModule(new JavaTimeModule());
        ReleaseManifest manifest =
                ReleaseManifest.read(jsonFileToJsonNode("output/output-manifest-Full.json", JSON));

        assertNotNull(manifest);
    }

    @Test
    void testReleaseIdGeneration() throws Exception {
        Method method = DiscoveryService.class.getDeclaredMethod("generateReleaseId", JsonNode.class);

        method.setAccessible(true);
        JsonNode manifestNode = JSON.readTree(readFileFromClasspath("example-download-lambda/download-test-manifest.json"));

        UUID uuid = (UUID)(method.invoke(discoveryService, manifestNode));

        assertNotNull(uuid);
        assertFalse(uuid.toString().isBlank());
    }

    @ParameterizedTest
    @ValueSource(longs = {471, 2147483648L})
    void addingZipSizeKeepsTheHistoricalReleaseId(long sizeBytes) throws Exception {
        Method method = DiscoveryService.class.getDeclaredMethod("generateReleaseId", JsonNode.class);
        method.setAccessible(true);
        JsonNode historicalManifest = jsonFileToJsonNode(
                "example-download-lambda/download-test-manifest.json", JSON);
        JsonNode historicalIdentity = historicalManifest.deepCopy();
        historicalIdentity.findValues("zip")
                .forEach(zip -> ((ObjectNode) zip).remove("url"));
        UUID expectedReleaseId = UUID.nameUUIDFromBytes(JSON.writeValueAsBytes(historicalIdentity));

        JsonNode sizedManifest = historicalManifest.deepCopy();
        sizedManifest.findValues("zip")
                .forEach(zip -> ((ObjectNode) zip).put("size", sizeBytes));

        assertEquals(expectedReleaseId, method.invoke(discoveryService, historicalManifest));
        assertEquals(expectedReleaseId, method.invoke(discoveryService, sizedManifest));
        assertEquals(sizeBytes, sizedManifest.path("add_gb_royalmailaddress")
                .path("zip").path("size").longValue());
        assertTrue(historicalManifest.path("add_gb_royalmailaddress")
                .path("zip").path("size").isMissingNode());
    }

    @Test
    void testReleaseIdGenerationParseFailure() throws Exception {
        Method method = DiscoveryService.class.getDeclaredMethod("generateReleaseId", JsonNode.class);

        method.setAccessible(true);
        JsonNode manifestNode = JSON.readTree(readFileFromClasspath("example-download-lambda/download-test-manifest.json"));

        ObjectMapper mockJson = mock(ObjectMapper.class);
        when(mockJson.writeValueAsString(any(JsonNode.class))).thenThrow(new JsonParseException(null, "Error writing manifest String"));

        discoveryService = new DiscoveryService(s3Client, osClient, commands, properties, mockJson);

        InvocationTargetException exception = assertThrows(InvocationTargetException.class,
                () -> method.invoke(discoveryService, manifestNode));

        assertInstanceOf(PermanentFailureException.class, exception.getCause());
        assertTrue(exception.getCause().getMessage()
                .contains("Failed to parse manifest to derive ReleaseId"));
    }

    @Test
    void shouldThrowExceptionEmptyDatasets() {
        when(properties.datasets()).thenReturn(new ArrayList<>());

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> new DiscoveryService(s3Client, osClient, commands, properties, JSON));

        assertEquals("No datasets defined", exception.getMessage());
    }

    @ParameterizedTest
    @CsvSource(
            value = {"NULL, Missing FEED", "'', Missing FEED", "DAILY, 'Invalid FEED: expected MONTHLY or COU'"},
            nullValues = "NULL")
    void missingOrInvalidFeedFailsAtStartUp(String feed, String expectedMessage) {
        when(properties.feed()).thenReturn(feed);

        IllegalArgumentException exception =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new DiscoveryService(s3Client, osClient, commands, properties, JSON));

        assertEquals(expectedMessage, exception.getMessage());
    }

    @ParameterizedTest
    @CsvSource(
            value = {
                "NULL, Missing OS_PACKAGE_ID",
                "'', Missing OS_PACKAGE_ID",
                "../26094, 'Invalid OS_PACKAGE_ID: expected digits only'"
            },
            nullValues = "NULL")
    void missingOrInvalidOsPackageIdFailsAtStartUp(String osPackageId, String expectedMessage) {
        when(properties.osPackageId()).thenReturn(osPackageId);

        IllegalArgumentException exception =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new DiscoveryService(s3Client, osClient, commands, properties, JSON));

        assertEquals(expectedMessage, exception.getMessage());
    }

    @Test
    void fullNamingAnotherPackageNeedsAttentionWithFeedMismatchAndWritesNothing() {
        when(properties.osPackageId()).thenReturn("26094");
        discoveryService = new DiscoveryService(s3Client, osClient, commands, properties, JSON);

        NeedsAttentionException failure =
                assertThrows(
                        NeedsAttentionException.class,
                        () -> discoveryService.discover(FULL_REQUEST_JSON));

        assertEquals(NeedsAttentionException.FEED_MISMATCH, failure.reasonCode());
        verifyNoInteractions(s3Client, osClient, commands);
    }

    @Test
    void fullOnAFunctionWhoseFeedIsNotMonthlyNeedsAttentionWithFeedMismatchAndWritesNothing() {
        when(properties.feed()).thenReturn("COU");
        discoveryService = new DiscoveryService(s3Client, osClient, commands, properties, JSON);

        NeedsAttentionException failure =
                assertThrows(
                        NeedsAttentionException.class,
                        () -> discoveryService.discover(FULL_REQUEST_JSON));

        assertEquals(NeedsAttentionException.FEED_MISMATCH, failure.reasonCode());
        verifyNoInteractions(s3Client, osClient, commands);
    }

    @Test
    void shouldThrowsTransientFailureExceptionFailToPutObjectSaveToS3Bucket() {
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenThrow(S3Exception.builder().build());
        discoveryService = new DiscoveryService(s3Client, osClient, commands, properties, JSON);
        assertThrows(TransientFailureException.class, () -> doCallSaveToS3Bucket(discoveryService));
    }

    @Test
    void shouldThrowsPermanentFailureExceptionFailToParsePayloadSaveToS3Bucket() throws Exception {
        ObjectMapper mockJson = mock(ObjectMapper.class);
        when(mockJson.writeValueAsString(any())).thenThrow(new JsonParseException(null, "Error writing payload String"));
        discoveryService = new DiscoveryService(s3Client, osClient, commands, properties, mockJson);
        assertThrows(PermanentFailureException.class, () -> doCallSaveToS3Bucket(discoveryService));
    }

    private void doCallSaveToS3Bucket(DiscoveryService discoveryService) throws Exception {
        String payload = "{}";
        String bucket = "bucket";
        String key = "key";
        Method method = DiscoveryService.class.getDeclaredMethod("saveToS3Bucket", Object.class,
                String.class, String.class);
        method.setAccessible(true);

        try {
            method.invoke(discoveryService, payload, bucket, key);
        } catch (InvocationTargetException e) {
            throw (Exception)e.getCause();
        }

    }

    private record S3PutRequestBodyMatcher<T>(String expectedBodyJson, Class<T> clazz) implements ArgumentMatcher<RequestBody> {

        @Override
            public boolean matches(RequestBody requestBody) {
                boolean valid = false;
                try {
                    T expected = JSON.readValue(expectedBodyJson, clazz);
                    T test = JSON.readValue(requestBody.contentStreamProvider().newStream(), clazz);
                    if (expected != null && expected.equals(test)) {
                        valid = true;
                    }
                } catch (Exception exception) {
                    exception.printStackTrace();
                    return false;
                }
                return valid;
            }

            @Override
            public Class<RequestBody> type() {
                return RequestBody.class;
            }
        }

    private record S3PutReleaseManifestRequestBodyMatcher(ReleaseManifest expectedManifest)
                implements ArgumentMatcher<RequestBody> {

        @Override
            public boolean matches(RequestBody requestBody) {
                boolean valid = false;
                try {
                    ReleaseManifest test =
                            ReleaseManifest.read(
                                    JSON.readTree(requestBody.contentStreamProvider().newStream()));
                    if (expectedManifest != null) {
                        assertEquals(expectedManifest.json(), test.json());
                    }
                    valid = true;
                } catch (Exception exception) {
                    exception.printStackTrace();
                }
                return valid;
            }

            @Override
            public Class<RequestBody> type() {
                return RequestBody.class;
            }
        }
}
