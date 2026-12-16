package uk.gov.companieshouse.addresslookup.lambda.download.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.amazonaws.services.lambda.runtime.Context;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadPlan;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.AcquisitionProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsClient;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsHttpStatusException;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.StreamingS3;
import uk.gov.companieshouse.addresslookup.lambda.shared.testsupport.FakeS3;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.logging.StructuredLogger;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.DatasetDefault;
import uk.gov.companieshouse.release.model.Download;
import uk.gov.companieshouse.release.model.ReleaseManifest;
import uk.gov.companieshouse.release.model.SupplyType;

@ExtendWith(MockitoExtension.class)
final class DownloadServiceTest {
    private static final Logger STRUCTURED_LOGGER =
            (Logger) LoggerFactory.getLogger(StructuredLogger.class);
    private static final String BUCKET = "landing-bucket";
    private static final String PLAN_KEY =
            "landing/monthly_full/12345/159159/manifest/data_package_manifest.json";
    private static final String RELEASE_ID = "4b845f1a-b0dc-33f1-b76b-b76bb7cd0c56";
    private static final String DATASET = "add_gb_royalmailaddress";
    private static final String FEED = "MONTHLY";
    private static final DownloadResponse.Version VERSION =
            new DownloadResponse.Version("12345", "159159");
    private static final String NOT_STARTED = "Not started";
    private static final String BUILT_ADDRESS = "add_gb_builtaddress";
    private static final String BUILT_ADDRESS_ORDER_SUMMARY_FILE_NAME =
            BUILT_ADDRESS + "_orderSummary.json";
    private static final String BUILT_ADDRESS_ZIP_KEY =
            "landing/monthly_full/12345/159159/downloads/" + BUILT_ADDRESS + ".zip";
    private static final String BUILT_ADDRESS_ORDER_SUMMARY_KEY =
            "landing/monthly_full/12345/159159/downloads/" + BUILT_ADDRESS_ORDER_SUMMARY_FILE_NAME;
    private static final String ZIP_KEY =
            "landing/monthly_full/12345/159159/downloads/" + DATASET + ".zip";
    private static final String ORDER_SUMMARY_FILE_NAME = DATASET + "_orderSummary.json";
    private static final String ORDER_SUMMARY_KEY =
            "landing/monthly_full/12345/159159/downloads/" + ORDER_SUMMARY_FILE_NAME;
    private static final String ORDER_SUMMARY_URL =
            "https://api.os.uk/downloads/v1/dataPackages/12345/versions/159159/downloads?fileName="
                    + ORDER_SUMMARY_FILE_NAME;
    // Raw OS bytes, with spaces, so a test can see they are stored as they are.
    private static final byte[] ORDER_SUMMARY_BYTES =
            "{\n  \"featureName\" : \"add-gb-royalmailaddress\",\n  \"recordCount\" : 1870000\n}"
                    .getBytes(StandardCharsets.UTF_8);

    @Mock private OsClient os;

    @Mock private Context context;

    @Test
    void downloadsOnlyTheDatasetNamedByTheEventBridgeCommand() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        JsonNode manifest = manifestWithSelectedMd5(md5(zip));
        var s3 = new FakeS3();
        s3.objects.put(PLAN_KEY, JSON.writeValueAsBytes(manifest));
        presentOrderSummary(s3);
        String expectedUrl = manifest.path(DATASET).path("zip").path("url").asText();
        when(os.download(expectedUrl)).thenReturn(new ByteArrayInputStream(zip));
        when(context.getRemainingTimeInMillis()).thenReturn(900000);

        var service = new DownloadService(s3.client(), os, properties());

        assertEquals(completeResponse(), service.download(plan(manifest), context));

        String expectedZipKey = "landing/monthly_full/12345/159159/downloads/" + DATASET + ".zip";
        verify(os).download(expectedUrl);
        assertEquals(List.of(expectedZipKey), s3.completedKeys);
        assertEquals("retention=download", s3.tagging.get(expectedZipKey));
        var extractionInput = KeyLayout.parseLandingObject(s3.completedKeys.getFirst());
        assertEquals(KeyLayout.Feed.MONTHLY_FULL, extractionInput.packageVersion().feed());
        assertEquals("12345", extractionInput.packageVersion().packageId());
        assertEquals("159159", extractionInput.packageVersion().versionId());
        assertEquals(Dataset.named(DATASET), extractionInput.dataset());
        assertEquals(KeyLayout.LandingFileType.ZIP, extractionInput.fileType());
        assertTrue(s3.completedKeys.stream().noneMatch(k -> k.contains("add_gb_builtaddress")));
        assertTrue(s3.objects.keySet().stream().noneMatch(k -> k.endsWith(".receipt.json")));
        String checksumKey =
                "control/metadata/checksums/"
                        + sha256(expectedZipKey.getBytes(StandardCharsets.UTF_8))
                        + ".json";
        JsonNode evidence = JSON.readTree(s3.objects.get(checksumKey));
        assertEquals(BUCKET, evidence.path("bucket").asText());
        assertEquals(expectedZipKey, evidence.path("key").asText());
        assertEquals(md5(zip), evidence.path("md5").asText());
        assertEquals(sha256(zip), evidence.path("sha256").asText());
        assertEquals(zip.length, evidence.path("bytes").asLong());
        assertFalse(evidence.path("versionId").asText().isBlank());
        assertTrue(
                s3.objects.keySet().stream().noneMatch(k -> k.endsWith(".download-attempt.json")));
    }

    @Test
    void rejectsNullPlan() {
        assertRejected(null, "Missing download plan");
    }

    @Test
    void rejectsPlanWithNullManifest() {
        assertRejected(new DownloadPlan(null, Map.of()), "Missing manifest entry");
    }

    @Test
    void doesNotPublishDownloadCompleteEventAfterSuccessfulDownload() throws Exception {
        byte[] zip = "event zip bytes".getBytes(StandardCharsets.UTF_8);
        var s3 = new FakeS3();
        JsonNode manifest = manifestWithSelectedMd5(md5(zip));
        s3.objects.put(PLAN_KEY, JSON.writeValueAsBytes(manifest));
        presentOrderSummary(s3);
        when(os.download(anyString())).thenReturn(new ByteArrayInputStream(zip));
        when(context.getRemainingTimeInMillis()).thenReturn(900000);

        var service = new DownloadService(s3.client(), os, properties());

        assertEquals(completeResponse(), service.download(plan(manifest), context));

        assertEquals(1, s3.completedKeys.size());
    }

    @Test
    void doesNotPublishEventOnChecksumMismatch() throws Exception {
        var s3 = new FakeS3();
        s3.objects.put(PLAN_KEY, fixtureBytes("4b845f1a-b0dc-33f1-b76b-b76bb7cd0c56.json"));
        when(os.download(anyString()))
                .thenAnswer(
                        _ ->
                                new ByteArrayInputStream(
                                        "wrong content".getBytes(StandardCharsets.UTF_8)));
        when(context.getRemainingTimeInMillis()).thenReturn(900000);

        var service = new DownloadService(s3.client(), os, properties());

        assertEquals(
                needsAttentionResponse("CHECKSUM_MISMATCH"), service.download(plan(), context));
        assertTrue(s3.objects.keySet().stream().noneMatch(k -> k.endsWith(".receipt.json")));
    }

    private void assertRejected(DownloadPlan downloadPlan, String expectedMessage) {
        var s3 = new FakeS3();
        var service = new DownloadService(s3.client(), os, properties());

        var failure =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> service.download(downloadPlan, context));

        assertEquals(expectedMessage, failure.getMessage());
        assertTrue(s3.objects.isEmpty());
        assertTrue(s3.uploads.isEmpty());
        verifyNoInteractions(os);
    }

    @Test
    void checksumMismatchIsRetriedOnceThenNeedsAttention() throws Exception {
        var s3 = new FakeS3();
        s3.objects.put(PLAN_KEY, fixtureBytes("4b845f1a-b0dc-33f1-b76b-b76bb7cd0c56.json"));
        when(os.download(anyString()))
                .thenAnswer(
                        _ ->
                                new ByteArrayInputStream(
                                        "wrong content".getBytes(StandardCharsets.UTF_8)));
        var service = new DownloadService(s3.client(), os, properties());
        var downloadEvent = plan();
        when(context.getRemainingTimeInMillis()).thenReturn(900000);
        var appender = captureStructuredLogs();

        DownloadResponse response;
        try {
            response = service.download(downloadEvent, context);
        } finally {
            stopCapturingStructuredLogs(appender);
        }

        assertEquals(needsAttentionResponse("CHECKSUM_MISMATCH"), response);
        verify(os, times(2)).download(anyString());
        assertEquals(2, s3.abortedUploads, "each mismatched upload should be aborted");
        assertTrue(s3.completedKeys.isEmpty(), "checksum mismatch must not complete a ZIP object");
        assertTrue(s3.objects.keySet().stream().noneMatch(k -> k.endsWith(".receipt.json")));
        ILoggingEvent needsAttentionLog = needsAttentionLog(appender);
        assertEquals(Level.ERROR, needsAttentionLog.getLevel());
        assertEquals("CHECKSUM_MISMATCH", structuredField(needsAttentionLog, "reason_code"));
        assertEquals(DATASET + ".zip", structuredField(needsAttentionLog, "file_name"));
        assertEquals(RELEASE_ID, structuredField(needsAttentionLog, "release_id"));
    }

    @Test
    void checksumMismatchThenMatchCompletesOnTheInRunRetry() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        var s3 = new FakeS3();
        presentOrderSummary(s3);
        when(os.download(anyString()))
                .thenReturn(
                        new ByteArrayInputStream("wrong content".getBytes(StandardCharsets.UTF_8)))
                .thenReturn(new ByteArrayInputStream(zip));
        when(context.getRemainingTimeInMillis()).thenReturn(900000);
        var service = new DownloadService(s3.client(), os, properties());

        assertEquals(
                completeResponse(),
                service.download(plan(), context));
        verify(os, times(2)).download(anyString());
        assertEquals(1, s3.completedKeys.size());
    }

    @ParameterizedTest
    @CsvSource({"3, ab", "3, abcd", "2147483648, abc"})
    void sizeMismatchIsRetriedOnceThenNeedsAttention(long expectedSizeBytes, String content)
            throws Exception {
        byte[] zip = content.getBytes(StandardCharsets.UTF_8);
        var manifest = manifestWithSelectedMd5(md5(zip));
        ((ObjectNode) manifest.path(DATASET).path("zip")).put("size", expectedSizeBytes);
        var s3 = new FakeS3();
        when(os.download(anyString())).thenAnswer(_ -> new ByteArrayInputStream(zip));
        var service = new DownloadService(s3.client(), os, properties());

        ILoggingEvent failureLog =
                downloadAndCaptureFailureLog(
                        service, plan(manifest), needsAttentionResponse("SIZE_MISMATCH"));

        assertEquals(Level.ERROR, failureLog.getLevel());
        assertEquals("SIZE_MISMATCH", structuredField(failureLog, "reason_code"));
        verify(os, times(2)).download(anyString());
        assertEquals(2, s3.abortedUploads);
        assertTrue(s3.completedKeys.isEmpty());
        assertTrue(s3.objects.isEmpty());
    }

    @Test
    void sizeMismatchThenMatchCompletesOnTheInRunRetry() throws Exception {
        byte[] zip = "abc".getBytes(StandardCharsets.UTF_8);
        var manifest = manifestWithSelectedMd5(md5(zip));
        ((ObjectNode) manifest.path(DATASET).path("zip")).put("size", zip.length);
        var s3 = new FakeS3();
        presentOrderSummary(s3);
        when(os.download(anyString()))
                .thenReturn(new ByteArrayInputStream(new byte[] {1}))
                .thenReturn(new ByteArrayInputStream(zip));
        var service = new DownloadService(s3.client(), os, properties());

        var response = service.download(plan(manifest), context());

        assertEquals(completeResponse(), response);
        verify(os, times(2)).download(anyString());
        assertEquals(1, s3.abortedUploads);
        assertEquals(1, s3.completedKeys.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void integrityMismatchIsRetriedOnEveryRunUntilFixed(boolean checkSize) throws Exception {
        byte[] zip = "abc".getBytes(StandardCharsets.UTF_8);
        var manifest = manifestWithSelectedMd5(md5(zip));
        if (checkSize) {
            ((ObjectNode) manifest.path(DATASET).path("zip")).put("size", zip.length);
        }
        var supplierFixed = new AtomicBoolean();
        var s3 = new FakeS3();
        when(os.download(anyString())).thenAnswer(_ ->
                new ByteArrayInputStream(supplierFixed.get() ? zip : new byte[] {1}));
        var service = new DownloadService(s3.client(), os, properties());
        var downloadEvent = plan(manifest);

        String expectedReasonCode = checkSize ? "SIZE_MISMATCH" : "CHECKSUM_MISMATCH";
        for (int run = 1; run <= 2; run++) {
            ILoggingEvent failureLog = downloadAndCaptureFailureLog(
                    service, downloadEvent, needsAttentionResponse(expectedReasonCode));
            assertEquals(expectedReasonCode, structuredField(failureLog, "reason_code"));
            assertEquals(run * 2, s3.abortedUploads);
            assertTrue(s3.completedKeys.isEmpty());
            assertTrue(s3.objects.isEmpty());
        }

        supplierFixed.set(true);
        presentOrderSummary(s3);
        assertEquals(completeResponse(), service.download(downloadEvent, context()));
        assertEquals(completeResponse(), service.download(downloadEvent, context()));
        verify(os, times(5)).download(anyString());
        assertEquals(1, s3.completedKeys.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "null", "\"3\"", "1.5", "9223372036854775808"})
    void invalidSuppliedSizeNeedsAttentionWithoutDownloading(String sizeJson) throws Exception {
        var manifest = manifestWithSelectedMd5("0".repeat(32));
        ((ObjectNode) manifest.path(DATASET).path("zip")).set("size", JSON.readTree(sizeJson));
        var s3 = new FakeS3();
        var service = new DownloadService(s3.client(), os, properties());

        assertEquals(
                needsAttentionResponse("PERMANENT_FAILURE"),
                service.download(plan(manifest), context));

        verifyNoInteractions(os);
        assertTrue(s3.objects.isEmpty());
        assertTrue(s3.uploads.isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"401, OS_ACCESS_DENIED", "403, OS_ACCESS_DENIED", "404, OS_FILE_NOT_FOUND"})
    void osStatusOnListedZipNeedsAttentionAndNextRunCompletes(
            int statusCode, String expectedReasonCode) throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        var s3 = new FakeS3();
        presentOrderSummary(s3);
        when(os.download(anyString()))
                .thenThrow(new OsHttpStatusException(statusCode))
                .thenReturn(new ByteArrayInputStream(zip));
        when(context.getRemainingTimeInMillis()).thenReturn(900000);
        var service = new DownloadService(s3.client(), os, properties());
        var downloadEvent = plan();
        var appender = captureStructuredLogs();

        DownloadResponse firstResponse;
        try {
            firstResponse = service.download(downloadEvent, context);
        } finally {
            stopCapturingStructuredLogs(appender);
        }

        assertEquals(needsAttentionResponse("HTTP " + statusCode), firstResponse);
        assertEquals(
                expectedReasonCode,
                structuredField(needsAttentionLog(appender), "reason_code"));
        assertTrue(s3.completedKeys.isEmpty());

        // The cause is fixed, so the next run downloads the file again and completes.
        assertEquals(
                completeResponse(),
                service.download(downloadEvent, context));
        assertEquals(1, s3.completedKeys.size());
    }

    @ParameterizedTest
    @CsvSource({
        "429, IN_PROGRESS, TRANSIENT_FAILURE, 2",
        "500, IN_PROGRESS, TRANSIENT_FAILURE, 2",
        "400, NEEDS_ATTENTION, PERMANENT_FAILURE, 1"
    })
    void otherOsStatusReturnsJsonInsteadOfFailing(
            int statusCode,
            DownloadResponse.Status expectedStatus,
            String expectedReasonCode,
            int expectedDownloads)
            throws Exception {
        var s3 = new FakeS3();
        when(os.download(anyString())).thenThrow(new OsHttpStatusException(statusCode));
        List<Duration> retryWaits = new ArrayList<>();
        var service = new DownloadService(s3.client(), os, properties(), retryWaits::add);

        ILoggingEvent failureLog =
                downloadAndCaptureFailureLog(
                        service, plan(), failedResponse(expectedStatus, "HTTP " + statusCode));

        assertEquals(expectedReasonCode, structuredField(failureLog, "reason_code"));
        verify(os, times(expectedDownloads)).download(anyString());
        assertEquals(expectedDownloads - 1, retryWaits.size());
    }

    private static Stream<Exception> transientDownloadFailures() {
        return Stream.of(
                new OsHttpStatusException(429),
                new OsHttpStatusException(500),
                new OsHttpStatusException(503),
                new IOException("connection reset"));
    }

    @ParameterizedTest
    @MethodSource("transientDownloadFailures")
    void tooManyRequestsServerErrorsAndIoErrorsAreRetriedOnceAfterFiveSeconds(
            Exception transientFailure) throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        var s3 = new FakeS3();
        presentOrderSummary(s3);
        when(os.download(anyString()))
                .thenThrow(transientFailure)
                .thenReturn(new ByteArrayInputStream(zip));
        List<Duration> retryWaits = new ArrayList<>();
        var service = new DownloadService(s3.client(), os, properties(), retryWaits::add);

        assertEquals(completeResponse(), service.download(plan(), context()));

        assertEquals(List.of(Duration.ofSeconds(5)), retryWaits);
        verify(os, times(2)).download(anyString());
        assertEquals(List.of(ZIP_KEY), s3.completedKeys);
    }

    @Test
    void retryThatFailsAgainReturnsInProgressAndTheNextRunDownloadsTheFile() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        var s3 = new FakeS3();
        presentOrderSummary(s3);
        when(os.download(anyString()))
                .thenThrow(new OsHttpStatusException(429))
                .thenThrow(new OsHttpStatusException(429))
                .thenReturn(new ByteArrayInputStream(zip));
        List<Duration> retryWaits = new ArrayList<>();
        var service = new DownloadService(s3.client(), os, properties(), retryWaits::add);
        var downloadPlan = plan();

        assertEquals(
                failedResponse(DownloadResponse.Status.IN_PROGRESS, "HTTP 429"),
                service.download(downloadPlan, context()));
        assertEquals(List.of(Duration.ofSeconds(5)), retryWaits);
        assertTrue(s3.completedKeys.isEmpty());

        assertEquals(completeResponse(), service.download(downloadPlan, context()));
        verify(os, times(3)).download(anyString());
        assertEquals(List.of(ZIP_KEY), s3.completedKeys);
    }

    @Test
    void deadlineApproachingIsNotRetried() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        var s3 = new FakeS3();
        when(os.download(anyString())).thenReturn(new ByteArrayInputStream(zip));
        // Less than the StreamingS3 deadline margin of 30 s is left.
        when(context.getRemainingTimeInMillis()).thenReturn(10_000);
        List<Duration> retryWaits = new ArrayList<>();
        var service = new DownloadService(s3.client(), os, properties(), retryWaits::add);

        assertEquals(
                failedResponse(DownloadResponse.Status.IN_PROGRESS, "ZIP_FILE_UPLOAD_FAILURE"),
                service.download(plan(), context));

        verify(os).download(anyString());
        assertTrue(retryWaits.isEmpty());
        assertTrue(s3.completedKeys.isEmpty());
    }

    @Test
    void interruptDuringTheRetryWaitReturnsInProgressWithoutASecondDownload() throws Exception {
        var s3 = new FakeS3();
        when(os.download(anyString())).thenThrow(new OsHttpStatusException(503));
        var service =
                new DownloadService(
                        s3.client(),
                        os,
                        properties(),
                        _ -> {
                            throw new InterruptedException("run stopped");
                        });

        try {
            assertEquals(
                    failedResponse(DownloadResponse.Status.IN_PROGRESS, "ZIP_FILE_UPLOAD_FAILURE"),
                    service.download(plan(), context()));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        verify(os).download(anyString());
    }

    private static DownloadResponse needsAttentionResponse(String lastError) {
        return failedResponse(DownloadResponse.Status.NEEDS_ATTENTION, lastError);
    }

    // The ZIP failed, so its order summary was not started.
    private static DownloadResponse failedResponse(DownloadResponse.Status status, String lastError) {
        boolean needsAttention = status == DownloadResponse.Status.NEEDS_ATTENTION;
        return new DownloadResponse(
                status,
                SupplyType.FULL,
                FEED,
                needsAttention ? DownloadService.DOWNLOAD_FAILED : null,
                VERSION,
                0,
                2,
                List.of(
                        new DownloadResponse.FailedFile(DATASET + ".zip", needsAttention, lastError),
                        new DownloadResponse.FailedFile(ORDER_SUMMARY_FILE_NAME, false, NOT_STARTED)));
    }

    // The ZIP and the order summary are both present.
    private static DownloadResponse completeResponse() {
        return new DownloadResponse(
                DownloadResponse.Status.COMPLETE, SupplyType.FULL, FEED, null, VERSION, 2, 0, List.of());
    }

    // The ZIP is present and the order summary failed.
    private static DownloadResponse orderSummaryFailedResponse(String lastError) {
        return new DownloadResponse(
                DownloadResponse.Status.NEEDS_ATTENTION,
                SupplyType.FULL,
                FEED,
                DownloadService.DOWNLOAD_FAILED,
                VERSION,
                1,
                1,
                List.of(new DownloadResponse.FailedFile(ORDER_SUMMARY_FILE_NAME, true, lastError)));
    }

    private static ILoggingEvent downloadAndCaptureFailureLog(
            DownloadService service, DownloadPlan downloadPlan, DownloadResponse expected) {
        var appender = captureStructuredLogs();
        DownloadResponse response;
        try {
            response = service.download(downloadPlan, context());
        } finally {
            stopCapturingStructuredLogs(appender);
        }
        assertEquals(expected, response);
        ILoggingEvent failureLog = needsAttentionLog(appender);
        assertEquals(expected.status().name(), structuredField(failureLog, "status"));
        return failureLog;
    }

    private static Context context() {
        Context lambdaContext = mock(Context.class);
        lenient().when(lambdaContext.getRemainingTimeInMillis()).thenReturn(900000);
        return lambdaContext;
    }

    private static ILoggingEvent needsAttentionLog(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream()
                .filter(log -> DownloadService.DOWNLOAD_FILE_FAILED_MESSAGE.equals(log.getMessage()))
                .findFirst()
                .orElseThrow();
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

    @ParameterizedTest
    @ValueSource(classes = {IOException.class, InterruptedException.class})
    void osClientIoOrInterruptFailureReturnsInProgress(Class<? extends Exception> exceptionClass)
            throws Exception {
        Exception thrownException =
                exceptionClass.getConstructor(String.class).newInstance("exception message");
        var s3 = new FakeS3();
        when(os.download(anyString())).thenThrow(thrownException);
        List<Duration> retryWaits = new ArrayList<>();
        var service = new DownloadService(s3.client(), os, properties(), retryWaits::add);

        try {
            ILoggingEvent failureLog =
                    downloadAndCaptureFailureLog(
                            service,
                            plan(),
                            failedResponse(
                                    DownloadResponse.Status.IN_PROGRESS, "ZIP_FILE_UPLOAD_FAILURE"));
            assertEquals("ZIP_FILE_UPLOAD_FAILURE", structuredField(failureLog, "reason_code"));
            assertEquals(
                    exceptionClass == InterruptedException.class,
                    Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        // An I/O error is retried once. An interrupt stops the run, so it is not retried.
        int expectedDownloads = exceptionClass == IOException.class ? 2 : 1;
        verify(os, times(expectedDownloads)).download(anyString());
        assertEquals(expectedDownloads - 1, retryWaits.size());
    }

    @ParameterizedTest
    @MethodSource("existingObjectVerificationCausesAndExpectedStatus")
    void existingObjectVerificationFailureReturnsJsonByCause(
            Throwable cause, DownloadResponse.Status expectedStatus) throws Exception {
        byte[] zip = ("zip for add_gb_royalmailaddress").getBytes(StandardCharsets.UTF_8);
        var manifest = manifestWithMd5(DATASET, md5(zip));
        when(os.download(anyString())).thenReturn(new ByteArrayInputStream(zip));

        try (var _ =
                mockConstruction(
                        StreamingS3.class,
                        (mock, ignore) ->
                                when(mock.putOverwrite(
                                                any(InputStream.class),
                                                anyString(),
                                                anyString(),
                                                anyString(),
                                                isNull(),
                                                anyLong(),
                                                anyString()))
                                        .thenThrow(
                                                new StreamingS3.ExistingObjectVerificationException(
                                                        cause)))) {
            var service = new DownloadService(new FakeS3().client(), os, properties());

            ILoggingEvent failureLog =
                    downloadAndCaptureFailureLog(
                            service,
                            plan(manifest),
                            failedResponse(expectedStatus, "ZIP_FILE_UPLOAD_FAILURE"));

            assertEquals("ZIP_FILE_UPLOAD_FAILURE", structuredField(failureLog, "reason_code"));
            assertEquals(RELEASE_ID, structuredField(failureLog, "release_id"));
        }
    }

    private static Stream<Arguments> existingObjectVerificationCausesAndExpectedStatus() {
        return Stream.of(
                Arguments.of(new IOException(), DownloadResponse.Status.IN_PROGRESS),
                Arguments.of(
                        S3Exception.builder().statusCode(404).build(),
                        DownloadResponse.Status.NEEDS_ATTENTION),
                Arguments.of(
                        S3Exception.builder().statusCode(501).build(),
                        DownloadResponse.Status.IN_PROGRESS),
                Arguments.of(
                        new IllegalStateException("exception message"),
                        DownloadResponse.Status.NEEDS_ATTENTION));
    }

    @Test
    void headObjectServerErrorReturnsInProgressWithoutDownloading() throws Exception {
        S3Client s3Client = mock(S3Client.class, delegatesTo(new FakeS3().client()));
        doThrow(S3Exception.builder().statusCode(503).build())
                .when(s3Client)
                .headObject(any(HeadObjectRequest.class));
        var service = new DownloadService(s3Client, os, properties());

        ILoggingEvent failureLog =
                downloadAndCaptureFailureLog(
                        service,
                        plan(),
                        failedResponse(DownloadResponse.Status.IN_PROGRESS, "TRANSIENT_FAILURE"));

        assertEquals("TRANSIENT_FAILURE", structuredField(failureLog, "reason_code"));
        verifyNoInteractions(os);
    }

    @Test
    void headObjectNotFoundDownloadsTheFile() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        var s3 = new FakeS3();
        S3Client s3Client = mock(S3Client.class, delegatesTo(s3.client()));
        // Real S3 answers HeadObject for a missing key with 404.
        doThrow(S3Exception.builder().statusCode(404).build())
                .when(s3Client)
                .headObject(any(HeadObjectRequest.class));
        when(os.download(anyString())).thenReturn(new ByteArrayInputStream(zip));
        when(os.download(ORDER_SUMMARY_URL))
                .thenReturn(new ByteArrayInputStream(ORDER_SUMMARY_BYTES));
        var service = new DownloadService(s3Client, os, properties());

        assertEquals(completeResponse(), service.download(plan(), context()));

        assertEquals(List.of(ZIP_KEY, ORDER_SUMMARY_KEY), s3.completedKeys);
    }

    @Test
    void missingDigestAlgorithmReturnsNeedsAttention() throws Exception {
        var s3 = new FakeS3();
        when(os.download(anyString()))
                .thenReturn(new ByteArrayInputStream("zip bytes".getBytes(StandardCharsets.UTF_8)));
        var downloadEvent = plan();
        var digestFailure = new NoSuchAlgorithmException("MD5 not available");

        try (var _ =
                mockConstruction(
                        StreamingS3.class,
                        (mock, ignore) ->
                                when(mock.putOverwrite(
                                                any(InputStream.class),
                                                anyString(),
                                                anyString(),
                                                anyString(),
                                                isNull(),
                                                anyLong(), anyString()))
                                        .thenThrow(digestFailure))) {
            var service = new DownloadService(s3.client(), os, properties());

            ILoggingEvent failureLog =
                    downloadAndCaptureFailureLog(
                            service,
                            downloadEvent,
                            needsAttentionResponse("UNRECOGNISED_DIGEST_SCHEME"));

            assertEquals("UNRECOGNISED_DIGEST_SCHEME", structuredField(failureLog, "reason_code"));
            assertEquals(RELEASE_ID, structuredField(failureLog, "release_id"));
        }
        assertTrue(s3.objects.keySet().stream().noneMatch(key -> key.endsWith(".receipt.json")));
    }

    @Test
    void repeatedDownloadSkipsAFilePresentWithTheExpectedMd5Metadata() throws Exception {
        var s3 = new FakeS3();
        byte[] zip = "repeat download".getBytes(StandardCharsets.UTF_8);
        String zipKey = "landing/monthly_full/12345/159159/downloads/" + DATASET + ".zip";
        JsonNode manifest = manifestWithSelectedMd5(md5(zip));
        s3.objects.put(PLAN_KEY, JSON.writeValueAsBytes(manifest));
        s3.objects.put(zipKey, "old content".getBytes(StandardCharsets.UTF_8));
        presentOrderSummary(s3);
        when(os.download(anyString())).thenReturn(new ByteArrayInputStream(zip));
        var service = new DownloadService(s3.client(), os, properties());

        when(context.getRemainingTimeInMillis()).thenReturn(900000);
        assertEquals(completeResponse(), service.download(plan(manifest), context));
        assertEquals(completeResponse(), service.download(plan(manifest), context));
        assertEquals(List.of(zipKey), s3.completedKeys);
        verify(os).download(anyString());
        assertArrayEquals(zip, s3.objects.get(zipKey));
        assertTrue(s3.objects.keySet().stream().noneMatch(k -> k.endsWith(".receipt.json")));
    }

    @Test
    void manifestIsWrittenOnlyWhenEveryFileIsPresent() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        JsonNode manifest = manifestWithSelectedMd5(md5(zip));
        var s3 = new FakeS3();
        presentOrderSummary(s3);
        // The first run fails on the download and on its in-run retry.
        when(os.download(anyString()))
                .thenThrow(new OsHttpStatusException(500))
                .thenThrow(new OsHttpStatusException(500))
                .thenReturn(new ByteArrayInputStream(zip));
        var service = new DownloadService(s3.client(), os, properties(), _ -> {});
        var downloadEvent = plan(manifest);

        assertEquals(failedResponse(DownloadResponse.Status.IN_PROGRESS, "HTTP 500"),
                service.download(downloadEvent, context()));
        assertFalse(s3.objects.containsKey(PLAN_KEY), "no manifest while a file is missing");

        assertEquals(completeResponse(), service.download(downloadEvent, context()));
        assertEquals(
                ReleaseManifest.read(manifest).json(), JSON.readTree(s3.objects.get(PLAN_KEY)));
    }

    @Test
    void presentFilesAndManifestReturnCompleteWithoutRewritingTheManifest() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        JsonNode manifest = manifestWithSelectedMd5(md5(zip));
        var s3 = new FakeS3();
        presentOrderSummary(s3);
        when(os.download(anyString())).thenReturn(new ByteArrayInputStream(zip));
        var service = new DownloadService(s3.client(), os, properties());
        service.download(plan(manifest), context());
        byte[] storedManifest = s3.objects.get(PLAN_KEY);
        // A later run builds the manifest from a new version response, for example with a new URL.
        JsonNode laterManifest = manifest.deepCopy();
        ((ObjectNode) laterManifest.path(DATASET).path("zip"))
                .put("url", "https://api.os.uk/downloads/v1/later-url");

        assertEquals(completeResponse(), service.download(plan(laterManifest), context()));

        verify(os).download(anyString());
        assertArrayEquals(storedManifest, s3.objects.get(PLAN_KEY));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "md5", "size", "noMetadata"})
    void downloadsAgainWhenTheExistingZipIsNotPresentWithTheExpectedSizeAndMd5(String reason)
            throws Exception {
        var s3 = new FakeS3();
        byte[] zip = "repeat download".getBytes(StandardCharsets.UTF_8);
        JsonNode manifest = manifestWithSelectedMd5(md5(zip));
        ((ObjectNode) manifest.path(DATASET).path("zip")).put("size", zip.length);
        presentOrderSummary(s3);
        when(os.download(anyString())).thenAnswer(_ -> new ByteArrayInputStream(zip));
        when(context.getRemainingTimeInMillis()).thenReturn(900000);
        var service = new DownloadService(s3.client(), os, properties());
        DownloadPlan downloadPlan = plan(manifest);
        assertEquals(completeResponse(),
                service.download(downloadPlan, context));
        assertEquals(Map.of(StreamingS3.MD5_METADATA_KEY, md5(zip)), s3.metadata.get(ZIP_KEY));
        switch (reason) {
            case "missing" -> {
                s3.objects.remove(ZIP_KEY);
                s3.metadata.remove(ZIP_KEY);
            }
            case "md5" -> s3.metadata.put(ZIP_KEY, Map.of(StreamingS3.MD5_METADATA_KEY, "0".repeat(32)));
            case "size" -> s3.objects.put(ZIP_KEY, "repeat download plus".getBytes(StandardCharsets.UTF_8));
            case "noMetadata" -> s3.metadata.remove(ZIP_KEY);
            default -> throw new IllegalArgumentException(reason);
        }

        assertEquals(completeResponse(), service.download(downloadPlan, context));
        assertEquals(List.of(ZIP_KEY, ZIP_KEY), s3.completedKeys);
        assertArrayEquals(zip, s3.objects.get(ZIP_KEY));
    }

    @Test
    void orderSummaryIsDownloadedAsAFileWithItsRawBytes() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        JsonNode manifest = manifestWithSelectedMd5(md5(zip));
        String zipUrl = manifest.path(DATASET).path("zip").path("url").asText();
        var s3 = new FakeS3();
        when(os.download(zipUrl)).thenReturn(new ByteArrayInputStream(zip));
        when(os.download(ORDER_SUMMARY_URL))
                .thenReturn(new ByteArrayInputStream(ORDER_SUMMARY_BYTES));
        var service = new DownloadService(s3.client(), os, properties());

        assertEquals(completeResponse(), service.download(plan(manifest), context()));

        assertEquals(List.of(ZIP_KEY, ORDER_SUMMARY_KEY), s3.completedKeys);
        assertArrayEquals(ORDER_SUMMARY_BYTES, s3.objects.get(ORDER_SUMMARY_KEY));
        assertEquals(DownloadService.RETENTION_TAGGING, s3.tagging.get(ORDER_SUMMARY_KEY));
        assertEquals(
                Map.of(StreamingS3.MD5_METADATA_KEY, md5(ORDER_SUMMARY_BYTES)),
                s3.metadata.get(ORDER_SUMMARY_KEY));
        assertTrue(s3.objects.containsKey(PLAN_KEY));
    }

    @Test
    void orderSummaryPresentWithTheExpectedSizeAndMd5IsNotDownloadedAgain() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        JsonNode manifest = manifestWithSelectedMd5(md5(zip));
        var s3 = new FakeS3();
        presentZip(s3, zip);
        presentOrderSummary(s3);
        var service = new DownloadService(s3.client(), os, properties());

        assertEquals(completeResponse(), service.download(plan(manifest), context()));

        verifyNoInteractions(os);
        assertTrue(s3.completedKeys.isEmpty());
        assertTrue(s3.objects.containsKey(PLAN_KEY));
    }

    @Test
    void orderSummaryMismatchNamesTheOrderSummaryFileAndWritesNoManifest() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        JsonNode manifest = manifestWithSelectedMd5(md5(zip));
        var s3 = new FakeS3();
        presentZip(s3, zip);
        when(os.download(ORDER_SUMMARY_URL))
                .thenAnswer(_ -> new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)));
        var service = new DownloadService(s3.client(), os, properties());

        ILoggingEvent failureLog =
                downloadAndCaptureFailureLog(
                        service, plan(manifest), orderSummaryFailedResponse("SIZE_MISMATCH"));

        assertEquals(ORDER_SUMMARY_FILE_NAME, structuredField(failureLog, "file_name"));
        verify(os, times(2)).download(ORDER_SUMMARY_URL);
        assertFalse(s3.objects.containsKey(ORDER_SUMMARY_KEY));
        assertFalse(s3.objects.containsKey(PLAN_KEY), "no manifest while a file is missing");
    }

    @Test
    void missingOrderSummaryInThePlanNeedsAttention() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        JsonNode manifest = manifestWithSelectedMd5(md5(zip));
        var s3 = new FakeS3();
        presentZip(s3, zip);
        var service = new DownloadService(s3.client(), os, properties());

        ILoggingEvent failureLog =
                downloadAndCaptureFailureLog(
                        service,
                        new DownloadPlan(ReleaseManifest.read(manifest), Map.of()),
                        orderSummaryFailedResponse("PERMANENT_FAILURE"));

        assertEquals("PERMANENT_FAILURE", structuredField(failureLog, "reason_code"));
        verifyNoInteractions(os);
        assertFalse(s3.objects.containsKey(PLAN_KEY));
    }

    @Test
    void zipFailureListsItsOrderSummaryAsNotStartedAndCountsFiles() throws Exception {
        JsonNode manifest =
                manifestWithSelectedMd5(md5("local test zip bytes".getBytes(StandardCharsets.UTF_8)));
        var s3 = new FakeS3();
        presentBuiltAddressFiles(s3, manifest);
        when(os.download(anyString())).thenThrow(new OsHttpStatusException(404));
        var service = new DownloadService(s3.client(), os, twoDatasetProperties());

        assertEquals(
                new DownloadResponse(
                        DownloadResponse.Status.NEEDS_ATTENTION,
                        SupplyType.FULL,
                        FEED,
                        DownloadService.DOWNLOAD_FAILED,
                        VERSION,
                        2,
                        2,
                        List.of(
                                new DownloadResponse.FailedFile(DATASET + ".zip", true, "HTTP 404"),
                                new DownloadResponse.FailedFile(
                                        ORDER_SUMMARY_FILE_NAME, false, NOT_STARTED))),
                service.download(planWithBuiltAddress(manifest), context()));
        verify(os).download(anyString());
        assertFalse(s3.objects.containsKey(PLAN_KEY), "no manifest while a file is missing");
    }

    @Test
    void stoppedRunListsEveryFileAfterTheStopAsNotStarted() throws Exception {
        JsonNode manifest =
                manifestWithSelectedMd5(md5("local test zip bytes".getBytes(StandardCharsets.UTF_8)));
        var s3 = new FakeS3();
        when(os.download(anyString())).thenThrow(new InterruptedException("run stopped"));
        var service = new DownloadService(s3.client(), os, twoDatasetProperties());

        try {
            assertEquals(
                    new DownloadResponse(
                            DownloadResponse.Status.IN_PROGRESS,
                            SupplyType.FULL,
                            FEED,
                            null,
                            VERSION,
                            0,
                            4,
                            List.of(
                                    new DownloadResponse.FailedFile(
                                            BUILT_ADDRESS + ".zip", false, "ZIP_FILE_UPLOAD_FAILURE"),
                                    new DownloadResponse.FailedFile(
                                            BUILT_ADDRESS_ORDER_SUMMARY_FILE_NAME, false, NOT_STARTED),
                                    new DownloadResponse.FailedFile(
                                            DATASET + ".zip", false, NOT_STARTED),
                                    new DownloadResponse.FailedFile(
                                            ORDER_SUMMARY_FILE_NAME, false, NOT_STARTED))),
                    service.download(planWithBuiltAddress(manifest), context()));
        } finally {
            Thread.interrupted();
        }
        verify(os).download(anyString());
        assertTrue(s3.completedKeys.isEmpty());
    }

    @Test
    void builtAddressIsDownloadedFirstAndFilesOneAtATime() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        var s3 = new FakeS3();
        when(os.download(anyString()))
                .thenAnswer(
                        invocation -> {
                            // No other upload is open when a download starts.
                            assertTrue(s3.uploads.isEmpty());
                            return osFile(invocation.getArgument(0), zip);
                        });
        // The royal mail dataset is configured first.
        var service = new DownloadService(s3.client(), os, twoDatasetProperties());

        assertEquals(
                new DownloadResponse(
                        DownloadResponse.Status.COMPLETE,
                        SupplyType.FULL,
                        FEED,
                        null,
                        VERSION,
                        4,
                        0,
                        List.of()),
                service.download(planWithBuiltAddress(twoDatasetManifest(zip)), context()));
        assertEquals(
                List.of(BUILT_ADDRESS_ZIP_KEY, BUILT_ADDRESS_ORDER_SUMMARY_KEY, ZIP_KEY, ORDER_SUMMARY_KEY),
                s3.completedKeys);
    }

    @Test
    void firstFileOfARunStartsWithoutTheTimeGuard() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        var s3 = new FakeS3();
        when(os.download(anyString())).thenAnswer(invocation -> osFile(invocation.getArgument(0), zip));
        var service = new DownloadService(s3.client(), os, properties());

        // 50 s is less than the 60 s margin, so only the first file of the run starts.
        assertEquals(
                timeGuardStoppedOrderSummaryResponse(),
                service.download(plan(), contextWithRemainingMillis(new AtomicLong(50_000))));
        assertEquals(List.of(ZIP_KEY), s3.completedKeys);
        verify(os).download(anyString());
        assertFalse(s3.objects.containsKey(PLAN_KEY), "no manifest while a file is missing");
    }

    @Test
    void timeGuardStopsBeforeAFileAndNextRunDownloadsOnlyMissingFiles() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        var s3 = new FakeS3();
        when(os.download(anyString())).thenAnswer(invocation -> osFile(invocation.getArgument(0), zip));
        var service = new DownloadService(s3.client(), os, twoDatasetProperties());
        DownloadPlan downloadPlan = planWithBuiltAddress(twoDatasetManifest(zip));

        assertEquals(
                new DownloadResponse(
                        DownloadResponse.Status.IN_PROGRESS,
                        SupplyType.FULL,
                        FEED,
                        null,
                        VERSION,
                        1,
                        3,
                        List.of(
                                new DownloadResponse.FailedFile(
                                        BUILT_ADDRESS_ORDER_SUMMARY_FILE_NAME,
                                        false,
                                        DownloadService.TIME_GUARD_LAST_ERROR),
                                new DownloadResponse.FailedFile(DATASET + ".zip", false, NOT_STARTED),
                                new DownloadResponse.FailedFile(
                                        ORDER_SUMMARY_FILE_NAME, false, NOT_STARTED))),
                service.download(downloadPlan, contextWithRemainingMillis(new AtomicLong(50_000))));
        assertEquals(List.of(BUILT_ADDRESS_ZIP_KEY), s3.completedKeys);
        assertFalse(s3.objects.containsKey(PLAN_KEY), "no manifest while a file is missing");

        assertEquals(
                new DownloadResponse(
                        DownloadResponse.Status.COMPLETE,
                        SupplyType.FULL,
                        FEED,
                        null,
                        VERSION,
                        4,
                        0,
                        List.of()),
                service.download(downloadPlan, context()));
        assertEquals(
                List.of(BUILT_ADDRESS_ZIP_KEY, BUILT_ADDRESS_ORDER_SUMMARY_KEY, ZIP_KEY, ORDER_SUMMARY_KEY),
                s3.completedKeys);
        verify(os, times(4)).download(anyString());
        assertTrue(s3.objects.containsKey(PLAN_KEY));
    }

    @Test
    void timeGuardUsesTheMeasuredThroughputAfterAFileIsDownloaded() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        var s3 = new FakeS3();
        var remainingMillis = new AtomicLong(900_000);
        when(os.download(anyString()))
                .thenAnswer(
                        invocation -> {
                            // The ZIP takes 600 s, so the order summary needs far more than the
                            // 300 s left. At the start throughput it would need only the margin.
                            remainingMillis.set(300_000);
                            return osFile(invocation.getArgument(0), zip);
                        });
        var service = new DownloadService(s3.client(), os, properties());

        assertEquals(
                timeGuardStoppedOrderSummaryResponse(),
                service.download(plan(), contextWithRemainingMillis(remainingMillis)));
        verify(os).download(anyString());
    }

    @Test
    void timeGuardUsesTheStartThroughputUntilAFileIsDownloaded() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        JsonNode manifest = twoDatasetManifest(zip);
        // 3 GB at 10 MB/s is 300 s. With the 60 s margin this is more than the 300 s left.
        ((ObjectNode) manifest.path(DATASET).path("zip")).put("size", 3_000_000_000L);
        var s3 = new FakeS3();
        when(os.download(anyString())).thenThrow(new OsHttpStatusException(404));
        var service = new DownloadService(s3.client(), os, twoDatasetProperties());

        assertEquals(
                new DownloadResponse(
                        DownloadResponse.Status.NEEDS_ATTENTION,
                        SupplyType.FULL,
                        FEED,
                        DownloadService.DOWNLOAD_FAILED,
                        VERSION,
                        0,
                        4,
                        List.of(
                                new DownloadResponse.FailedFile(
                                        BUILT_ADDRESS + ".zip", true, "HTTP 404"),
                                new DownloadResponse.FailedFile(
                                        BUILT_ADDRESS_ORDER_SUMMARY_FILE_NAME, false, NOT_STARTED),
                                new DownloadResponse.FailedFile(
                                        DATASET + ".zip", false, DownloadService.TIME_GUARD_LAST_ERROR),
                                new DownloadResponse.FailedFile(
                                        ORDER_SUMMARY_FILE_NAME, false, NOT_STARTED))),
                service.download(
                        planWithBuiltAddress(manifest),
                        contextWithRemainingMillis(new AtomicLong(300_000))));
        verify(os).download(anyString());
    }

    @Test
    void timeGuardStopsBeforeTheInRunRetryOfALaterFile() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        var s3 = new FakeS3();
        when(os.download(anyString()))
                .thenAnswer(
                        invocation -> {
                            String url = invocation.getArgument(0);
                            if (url.equals(ORDER_SUMMARY_URL)) {
                                throw new OsHttpStatusException(429);
                            }
                            return osFile(url, zip);
                        });
        List<Duration> retryWaits = new ArrayList<>();
        var service = new DownloadService(s3.client(), os, properties(), retryWaits::add);

        // 64 s is enough for the order summary (60 s margin), but not for the 5 s wait as well.
        assertEquals(
                timeGuardStoppedOrderSummaryResponse(),
                service.download(plan(), contextWithRemainingMillis(new AtomicLong(64_000))));
        assertTrue(retryWaits.isEmpty());
        verify(os).download(ORDER_SUMMARY_URL);
        assertEquals(List.of(ZIP_KEY), s3.completedKeys);
    }

    @Test
    void inRunRetryOfTheFirstFileHasNoTimeGuard() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        var s3 = new FakeS3();
        when(os.download(anyString()))
                .thenThrow(new OsHttpStatusException(429))
                .thenReturn(new ByteArrayInputStream(zip));
        List<Duration> retryWaits = new ArrayList<>();
        var service = new DownloadService(s3.client(), os, properties(), retryWaits::add);

        assertEquals(
                timeGuardStoppedOrderSummaryResponse(),
                service.download(plan(), contextWithRemainingMillis(new AtomicLong(50_000))));
        assertEquals(List.of(Duration.ofSeconds(5)), retryWaits);
        verify(os, times(2)).download(anyString());
        assertEquals(List.of(ZIP_KEY), s3.completedKeys);
    }

    // The ZIP is present and the time guard stopped the run before the order summary.
    private static DownloadResponse timeGuardStoppedOrderSummaryResponse() {
        return new DownloadResponse(
                DownloadResponse.Status.IN_PROGRESS,
                SupplyType.FULL,
                FEED,
                null,
                VERSION,
                1,
                1,
                List.of(
                        new DownloadResponse.FailedFile(
                                ORDER_SUMMARY_FILE_NAME, false, DownloadService.TIME_GUARD_LAST_ERROR)));
    }

    // The bytes OS returns for a URL: the ZIP or the order summary.
    private static InputStream osFile(String url, byte[] zip) {
        return new ByteArrayInputStream(url.endsWith(".zip") ? zip : ORDER_SUMMARY_BYTES);
    }

    private static Context contextWithRemainingMillis(AtomicLong remainingMillis) {
        Context lambdaContext = mock(Context.class);
        lenient()
                .when(lambdaContext.getRemainingTimeInMillis())
                .thenAnswer(_ -> (int) remainingMillis.get());
        return lambdaContext;
    }

    // Both ZIPs of the fixture have the MD5 of these bytes.
    private static JsonNode twoDatasetManifest(byte[] zip) throws Exception {
        JsonNode manifest = manifestWithSelectedMd5(md5(zip));
        ((ObjectNode) manifest.path(BUILT_ADDRESS).path("zip")).put("md5", md5(zip));
        return manifest;
    }

    private static AcquisitionProperties properties() {
        return properties(List.of(new DatasetDefault(DATASET, "1.0")));
    }

    private static AcquisitionProperties twoDatasetProperties() {
        return properties(
                List.of(new DatasetDefault(DATASET, "1.0"), new DatasetDefault(BUILT_ADDRESS, "1.0")));
    }

    private static AcquisitionProperties properties(List<DatasetDefault> datasets) {
        return new AcquisitionProperties(
                "control-bucket",
                BUCKET,
                "event-bus",
                "redacted",
                "{}",
                512L * 1024L * 1024L,
                datasets,
                null,
                1024L * 1024L * 1024L,
                20,
                Duration.ofSeconds(20),
                Duration.ofSeconds(840),
                FEED,
                null);
    }

    // A plan with the royal mail and the built address datasets of the fixture.
    private static DownloadPlan planWithBuiltAddress(JsonNode manifest) throws Exception {
        return new DownloadPlan(
                ReleaseManifest.read(manifest),
                Map.of(
                        DATASET,
                        plan(manifest).orderSummaryDownloads().get(DATASET),
                        BUILT_ADDRESS,
                        new Download(
                                BUILT_ADDRESS_ORDER_SUMMARY_FILE_NAME,
                                "https://api.os.uk/downloads/v1/dataPackages/12345/versions/159159"
                                        + "/downloads?fileName="
                                        + BUILT_ADDRESS_ORDER_SUMMARY_FILE_NAME,
                                ORDER_SUMMARY_BYTES.length,
                                md5(ORDER_SUMMARY_BYTES))));
    }

    // Puts the built address ZIP and order summary in Landing as completed downloads would.
    private static void presentBuiltAddressFiles(FakeS3 s3, JsonNode manifest) throws Exception {
        s3.objects.put(BUILT_ADDRESS_ZIP_KEY, "built address zip".getBytes(StandardCharsets.UTF_8));
        s3.metadata.put(
                BUILT_ADDRESS_ZIP_KEY,
                Map.of(
                        StreamingS3.MD5_METADATA_KEY,
                        manifest.path(BUILT_ADDRESS).path("zip").path("md5").asText()));
        s3.objects.put(BUILT_ADDRESS_ORDER_SUMMARY_KEY, ORDER_SUMMARY_BYTES);
        s3.metadata.put(
                BUILT_ADDRESS_ORDER_SUMMARY_KEY,
                Map.of(StreamingS3.MD5_METADATA_KEY, md5(ORDER_SUMMARY_BYTES)));
    }

    private static DownloadPlan plan() throws Exception {
        byte[] zip = "local test zip bytes".getBytes(StandardCharsets.UTF_8);
        return plan(manifestWithSelectedMd5(md5(zip)));
    }

    // The order summary file comes from the version response, not from the manifest.
    private static DownloadPlan plan(JsonNode manifest) throws Exception {
        return new DownloadPlan(
                ReleaseManifest.read(manifest),
                Map.of(
                        DATASET,
                        new Download(
                                ORDER_SUMMARY_FILE_NAME,
                                ORDER_SUMMARY_URL,
                                ORDER_SUMMARY_BYTES.length,
                                md5(ORDER_SUMMARY_BYTES))));
    }

    // Puts the order summary in Landing as a completed download would, so a test that is about the
    // ZIP skips it.
    private static void presentOrderSummary(FakeS3 s3) throws Exception {
        s3.objects.put(ORDER_SUMMARY_KEY, ORDER_SUMMARY_BYTES);
        s3.metadata.put(
                ORDER_SUMMARY_KEY, Map.of(StreamingS3.MD5_METADATA_KEY, md5(ORDER_SUMMARY_BYTES)));
    }

    private static void presentZip(FakeS3 s3, byte[] zip) throws Exception {
        s3.objects.put(ZIP_KEY, zip);
        s3.metadata.put(ZIP_KEY, Map.of(StreamingS3.MD5_METADATA_KEY, md5(zip)));
    }

    private static JsonNode manifestWithSelectedMd5(String md5) throws Exception {
        return manifestWithMd5(DATASET, md5);
    }

    private static JsonNode manifestWithMd5(String dataset, String md5) throws Exception {
        ObjectNode manifest =
                (ObjectNode) JSON.readTree(fixtureBytes("4b845f1a-b0dc-33f1-b76b-b76bb7cd0c56.json"));
        ((ObjectNode) manifest.path(dataset).path("zip")).put("md5", md5);
        return manifest;
    }

    private static byte[] fixtureBytes(String name) throws Exception {
        try (var in =
                DownloadServiceTest.class.getResourceAsStream("/example-download-lambda/" + name)) {
            assertNotNull(in, "Missing fixture " + name);
            return in.readAllBytes();
        }
    }

    private static String md5(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
