package uk.gov.companieshouse.addresslookup.lambda.download;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.amazonaws.services.lambda.runtime.Context;
import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.s3.model.S3Exception;

import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadPlan;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse;
import uk.gov.companieshouse.addresslookup.lambda.download.service.DiscoveryService;
import uk.gov.companieshouse.addresslookup.lambda.download.service.DownloadService;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.AbstractLambdaFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.PermanentFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.TransientFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.AcquisitionApplication;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport;
import uk.gov.companieshouse.addresslookup.lambda.test.utils.TestUtils;
import uk.gov.companieshouse.logging.StructuredLogger;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.ReleaseManifest;
import uk.gov.companieshouse.release.model.SupplyType;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

@ExtendWith(MockitoExtension.class)
class HandlerTest {

    private static final Logger STRUCTURED_LOGGER =
            (Logger) LoggerFactory.getLogger(StructuredLogger.class);
    private static final String RELEASE_ID = "4b845f1a-b0dc-33f1-b76b-b76bb7cd0c56";
    private static final String DATASET_NAME = "add_gb_royalmailaddress";

    @Mock
    private DownloadService downloadService;

    @Mock
    private DiscoveryService discoveryService;

    @Mock
    private Context context;

    private Handler handler;

    private static final Map<String, Object> TEST_FULL_UPDATE_CURSOR_JSON =
            Map.of("dataPackageId", "20780",
            "lastProcessedVersionId", "130989",
            "lastProcessedDate", "2026-05-01");

    private static final DownloadResponse TEST_RESPONSE = new DownloadResponse(DownloadResponse.Status.COMPLETE,
            SupplyType.FULL, "130989", 6, 0, List.of());

    private static final String TEST_RESPONSE_JSON = """
            {"status":"COMPLETE","mode":"FULL","version":"130989","filesDone":6,"filesRemaining":0,"failed":[]}""";

    private static ReleaseManifest testManifest;
    @BeforeEach
    void setup() throws Exception {
        String testManifestJson = TestUtils.readFileFromClasspath("output/output-manifest-Full.json");
        testManifest = ReleaseManifest.read(RuntimeSupport.JSON.readTree(testManifestJson));
        try (MockedStatic<AcquisitionApplication> mockApp =
                Mockito.mockStatic(AcquisitionApplication.class)) {
            mockApp.when(() -> AcquisitionApplication.start(DownloadService.class))
                    .thenReturn(downloadService);
            mockApp.when(() -> AcquisitionApplication.start(DiscoveryService.class))
                    .thenReturn(discoveryService);
            handler = new Handler();
        }
    }

    @Test
    void shouldReturnResponseForSuccessfulDownload() throws Exception {
        DownloadPlan downloadPlan = new DownloadPlan(testManifest, Map.of());

        when(discoveryService.discover(TEST_FULL_UPDATE_CURSOR_JSON)).thenReturn(downloadPlan);
        when(downloadService.download(downloadPlan, context)).thenReturn(TEST_RESPONSE);

        DownloadResponse response = handler.handleRequest(TEST_FULL_UPDATE_CURSOR_JSON, context);

        assertEquals(TEST_RESPONSE, response);
        JsonNode serialisedResponse =
                RuntimeSupport.JSON.readTree(RuntimeSupport.JSON.writeValueAsBytes(response));
        assertTrue(serialisedResponse.isObject());
        assertEquals(6, serialisedResponse.size());
        assertEquals(TEST_RESPONSE_JSON, serialisedResponse.toString());
    }

    @Test
    void shouldReturnNeedsAttentionResponseWhenDiscoveryNeedsAttention() throws Exception {
        Map<String, Object> fullRequest =
                Map.of(
                        "mode", "FULL",
                        "versions", Map.of("data_package", "20780", "version_id", "130989"));
        when(discoveryService.discover(fullRequest))
                .thenThrow(
                        new NeedsAttentionException(
                                NeedsAttentionException.UNSUPPORTED_SCHEMA_VERSION,
                                "add_gb_royalmailaddress_orderSummary.json",
                                "Order summary version wrong",
                                null));
        when(discoveryService.datasetCount()).thenReturn(6);
        var appender = captureStructuredLogs();

        DownloadResponse response;
        try {
            response = handler.handleRequest(fullRequest, context);
        } finally {
            stopCapturingStructuredLogs(appender);
        }

        assertEquals(
                new DownloadResponse(
                        DownloadResponse.Status.NEEDS_ATTENTION,
                        SupplyType.FULL,
                        "130989",
                        0,
                        6,
                        List.of("add_gb_royalmailaddress_orderSummary.json")),
                response);
        ILoggingEvent needsAttentionLog = appender.list.getFirst();
        assertEquals(Level.ERROR, needsAttentionLog.getLevel());
        assertEquals(
                "UNSUPPORTED_SCHEMA_VERSION", structuredField(needsAttentionLog, "reason_code"));
        verifyNoInteractions(downloadService);
    }

    @Test
    void shouldReturnNeedsAttentionWithoutVersionForCouAccessDenied() throws Exception {
        Map<String, Object> couRequest = Map.of("mode", "COU");
        when(discoveryService.discover(couRequest))
                .thenThrow(
                        new NeedsAttentionException(
                                NeedsAttentionException.OS_ACCESS_DENIED,
                                null,
                                "OS HTTP status 403",
                                null));
        when(discoveryService.datasetCount()).thenReturn(6);

        JsonNode response =
                RuntimeSupport.JSON.valueToTree(handler.handleRequest(couRequest, context));

        assertEquals("NEEDS_ATTENTION", response.path("status").asText());
        assertEquals("COU", response.path("mode").asText());
        assertTrue(response.path("version").isMissingNode() || response.path("version").isNull());
        assertEquals(6, response.path("filesRemaining").asInt());
        assertTrue(response.path("failed").isEmpty());
    }

    private static Stream<Arguments> discoveryFailuresAndExpectedResults() {
        return Stream.of(
                Arguments.of(
                        TransientFailureException.builder().description("OS timed out").build(),
                        "IN_PROGRESS",
                        "TRANSIENT_FAILURE"),
                Arguments.of(
                        PermanentFailureException.builder().description("Bad cursor").build(),
                        "NEEDS_ATTENTION",
                        "PERMANENT_FAILURE"),
                Arguments.of(
                        new IllegalArgumentException("Missing version_id"),
                        "NEEDS_ATTENTION",
                        "PERMANENT_FAILURE"),
                Arguments.of(new NullPointerException(), "NEEDS_ATTENTION", "PERMANENT_FAILURE"),
                Arguments.of(
                        S3Exception.builder().statusCode(500).build(),
                        "IN_PROGRESS",
                        "TRANSIENT_FAILURE"),
                Arguments.of(
                        S3Exception.builder().statusCode(404).build(),
                        "NEEDS_ATTENTION",
                        "PERMANENT_FAILURE"));
    }

    @ParameterizedTest
    @MethodSource("discoveryFailuresAndExpectedResults")
    void discoveryFailureReturnsJsonInsteadOfFailingTheLambda(
            Exception failure, String expectedStatus, String expectedReasonCode)
            throws Exception {
        Map<String, Object> fullRequest =
                Map.of(
                        "mode", "FULL",
                        "versions", Map.of("data_package", "20780", "version_id", "130989"));
        when(discoveryService.discover(fullRequest)).thenThrow(failure);
        when(discoveryService.datasetCount()).thenReturn(6);
        var appender = captureStructuredLogs();

        JsonNode response;
        try {
            response = RuntimeSupport.JSON.valueToTree(handler.handleRequest(fullRequest, context));
        } finally {
            stopCapturingStructuredLogs(appender);
        }

        assertEquals(expectedStatus, response.path("status").asText());
        assertEquals("FULL", response.path("mode").asText());
        assertEquals("130989", response.path("version").asText());
        assertEquals(0, response.path("filesDone").asInt());
        assertEquals(6, response.path("filesRemaining").asInt());
        assertTrue(response.path("failed").isEmpty());
        ILoggingEvent failureLog = appender.list.getFirst();
        assertEquals(Handler.RUN_FAILED_MESSAGE, failureLog.getMessage());
        assertEquals(Level.ERROR, failureLog.getLevel());
        assertEquals(expectedStatus, structuredField(failureLog, "status"));
        assertEquals(expectedReasonCode, structuredField(failureLog, "reason_code"));
        verifyNoInteractions(downloadService);
    }

    @Test
    void downloadFailureUsesModeAndVersionFromTheManifest() throws Exception {
        DownloadPlan downloadPlan = new DownloadPlan(testManifest, Map.of());
        when(discoveryService.discover(TEST_FULL_UPDATE_CURSOR_JSON)).thenReturn(downloadPlan);
        when(downloadService.download(downloadPlan, context))
                .thenThrow(new IllegalArgumentException("Missing manifest entry"));
        when(discoveryService.datasetCount()).thenReturn(6);

        JsonNode response =
                RuntimeSupport.JSON.valueToTree(
                        handler.handleRequest(TEST_FULL_UPDATE_CURSOR_JSON, context));

        assertEquals("NEEDS_ATTENTION", response.path("status").asText());
        assertEquals(testManifest.type().name(), response.path("mode").asText());
        assertEquals(testManifest.versionId(), response.path("version").asText());
    }

    @Test
    void unknownModeReturnsNeedsAttentionWithoutMode() throws Exception {
        Map<String, Object> invalidRequest = Map.of("mode", "FRED");
        when(discoveryService.discover(invalidRequest))
                .thenThrow(new IllegalArgumentException("Unknown mode"));

        JsonNode response =
                RuntimeSupport.JSON.valueToTree(handler.handleRequest(invalidRequest, context));

        assertEquals("NEEDS_ATTENTION", response.path("status").asText());
        assertTrue(response.path("mode").isMissingNode() || response.path("mode").isNull());
    }

    private static Stream<Arguments> failuresWithReleaseIdAndDataset() {
        return Stream.of(
                Arguments.of(
                        TransientFailureException.builder()
                                .description("Failed to check if manifest already stored.")
                                .dataset(Dataset.named(DATASET_NAME))
                                .reasonCode("FAILED_TO_STORE_MANIFEST")
                                .releaseId(RELEASE_ID)
                                .build(),
                        "IN_PROGRESS"),
                Arguments.of(
                        PermanentFailureException.builder()
                                .description("MD5 not available")
                                .dataset(Dataset.named(DATASET_NAME))
                                .reasonCode("UNRECOGNISED_DIGEST_SCHEME")
                                .releaseId(RELEASE_ID)
                                .build(),
                        "NEEDS_ATTENTION"));
    }

    @ParameterizedTest
    @MethodSource("failuresWithReleaseIdAndDataset")
    void failureLogHasStatusReasonCodeReleaseIdAndDataset(
            AbstractLambdaFailureException failure, String expectedStatus) throws Exception {
        when(discoveryService.discover(TEST_FULL_UPDATE_CURSOR_JSON)).thenThrow(failure);
        var appender = captureStructuredLogs();

        try {
            handler.handleRequest(TEST_FULL_UPDATE_CURSOR_JSON, context);
        } finally {
            stopCapturingStructuredLogs(appender);
        }
        ILoggingEvent failureLog = appender.list.getFirst();
        assertEquals(expectedStatus, structuredField(failureLog, "status"));
        assertEquals(failure.reasonCode(), structuredField(failureLog, "reason_code"));
        assertEquals(RELEASE_ID, structuredField(failureLog, "release_id"));
        assertEquals(DATASET_NAME, structuredField(failureLog, "dataset"));
    }

    @Test
    void failureLogLeavesOutAbsentReleaseIdAndDataset() throws Exception {
        TransientFailureException failure =
                TransientFailureException.builder()
                        .description("Failed to read manifest")
                        .reasonCode("FAILED_TO_READ_MANIFEST")
                        .build();
        when(discoveryService.discover(TEST_FULL_UPDATE_CURSOR_JSON)).thenThrow(failure);
        var appender = captureStructuredLogs();

        try {
            handler.handleRequest(TEST_FULL_UPDATE_CURSOR_JSON, context);
        } finally {
            stopCapturingStructuredLogs(appender);
        }

        ILoggingEvent failureLog = appender.list.getFirst();
        assertEquals("FAILED_TO_READ_MANIFEST", structuredField(failureLog, "reason_code"));
        assertNull(structuredField(failureLog, "release_id"));
        assertNull(structuredField(failureLog, "dataset"));
    }

    private static ListAppender<ILoggingEvent> captureStructuredLogs() {
        var appender = new ListAppender<ILoggingEvent>();
        appender.setContext((LoggerContext) LoggerFactory.getILoggerFactory());
        appender.start();
        STRUCTURED_LOGGER.addAppender(appender);
        return appender;
    }

    private static void stopCapturingStructuredLogs(ListAppender<ILoggingEvent> appender) {
        STRUCTURED_LOGGER.detachAppender(appender);
        appender.stop();
    }

    private static String structuredField(ILoggingEvent event, String field) {
        for (Object argument : event.getArgumentArray()) {
            if (argument instanceof Map<?, ?> logData
                    && logData.get("data") instanceof Map<?, ?> data
                    && data.get(field) != null) {
                return data.get(field).toString();
            }
        }
        return null;
    }
}
