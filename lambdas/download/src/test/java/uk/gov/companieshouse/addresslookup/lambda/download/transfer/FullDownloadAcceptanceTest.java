package uk.gov.companieshouse.addresslookup.lambda.download.transfer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.only;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;

import com.amazonaws.services.lambda.runtime.Context;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.io.Serial;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationContext;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import uk.gov.companieshouse.addresslookup.lambda.download.Handler;
import uk.gov.companieshouse.addresslookup.lambda.download.discovery.DiscoveryService;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse.FailedFile;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse.Status;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse.Version;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.AcquisitionProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsClient;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.AcquisitionApplication;
import uk.gov.companieshouse.addresslookup.lambda.shared.testsupport.FakeS3;
import uk.gov.companieshouse.addresslookup.lambda.shared.testsupport.TestContext;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.release.model.DatasetDefault;
import uk.gov.companieshouse.release.model.ReleaseManifest;
import uk.gov.companieshouse.release.model.SupplyType;

@ExtendWith(MockitoExtension.class)
class FullDownloadAcceptanceTest {
    private static final String PACKAGE_ID = "26094";
    private static final String VERSION_ID = "158437";
    private static final Version VERSION = new Version(PACKAGE_ID, VERSION_ID);
    private static final String MONTHLY = "MONTHLY";
    private static final String LANDING_BUCKET = "test-landing";
    private static final String VERSION_URL_TEMPLATE =
            "https://os.example.test/downloads/v1/dataPackages/{dataPackage}/versions/{version}";
    private static final String VERSION_URL = VERSION_URL_TEMPLATE
            .replace("{dataPackage}", PACKAGE_ID).replace("{version}", VERSION_ID);
    private static final Map<String, Object> FULL_REQUEST = Map.of(
            "mode", "FULL", "versions", Map.of("data_package", PACKAGE_ID, "version_id", VERSION_ID));
    private static final String VERSION_PREFIX = "landing/monthly_full/26094/158437/";
    private static final String DOWNLOADS_PREFIX = VERSION_PREFIX + "downloads/";
    private static final String MANIFEST_KEY = VERSION_PREFIX + "manifest/data_package_manifest.json";
    private static final String CURSOR_PREFIX = "control/cursors/";
    private static final String SUMMARY_SUFFIX = "_orderSummary.json";
    private static final String LAST_DATASET = "add_isl_prebuildaddress";
    private static final String LAST_FILE = LAST_DATASET + SUMMARY_SUFFIX;
    private static final int FILE_COUNT = 12;
    private static final int RUN_MILLIS = 900_000;
    private static final List<DatasetDefault> DATASETS = List.of(
            new DatasetDefault("add_gb_royalmailaddress", "2.0"),
            new DatasetDefault("add_isl_royalmailaddress", "2.0"),
            new DatasetDefault("add_gb_builtaddress", "3.0"),
            new DatasetDefault("add_gb_prebuildaddress", "3.0"),
            new DatasetDefault("add_isl_builtaddress", "3.0"),
            new DatasetDefault(LAST_DATASET, "3.0"));
    private static final List<String> DOWNLOAD_ORDER = List.of(
            "add_gb_builtaddress.zip", "add_gb_builtaddress" + SUMMARY_SUFFIX,
            "add_gb_royalmailaddress.zip", "add_gb_royalmailaddress" + SUMMARY_SUFFIX,
            "add_isl_royalmailaddress.zip", "add_isl_royalmailaddress" + SUMMARY_SUFFIX,
            "add_gb_prebuildaddress.zip", "add_gb_prebuildaddress" + SUMMARY_SUFFIX,
            "add_isl_builtaddress.zip", "add_isl_builtaddress" + SUMMARY_SUFFIX,
            LAST_DATASET + ".zip", LAST_FILE);
    private static final Map<String, String> CURSORS = Map.of(
            CURSOR_PREFIX + PACKAGE_ID, "{\"dataPackageId\":\"26094\",\"lastProcessedVersionId\":\"156146\"}",
            CURSOR_PREFIX + "26088", "{\"dataPackageId\":\"26088\",\"lastProcessedVersionId\":\"158759\"}");

    @Mock private OsClient os;

    private FakeS3 storage;
    private S3Client s3;
    private DiscoveryService discovery;
    private DownloadService downloader;
    private Handler handler;
    private ObjectNode versionResponse;
    private final Map<String, byte[]> fileBodies = new HashMap<>();
    private final List<String> fileGets = new ArrayList<>();
    private final List<Integer> completedFilesAtGet = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        storage = new FakeS3();
        CURSORS.forEach((key, cursor) -> storage.objects.put(key, cursor.getBytes(UTF_8)));
        s3 = mock(S3Client.class, delegatesTo(storage.client()));
        startHandler();
        stubVersionAndSummaries();
    }

    private void startHandler() {
        var properties = new AcquisitionProperties(
                "test-control", LANDING_BUCKET, null, null, 1024 * 1024, DATASETS,
                VERSION_URL_TEMPLATE, 1024 * 1024, 1, Duration.ofSeconds(1), Duration.ofSeconds(1),
                MONTHLY, PACKAGE_ID);
        discovery = new DiscoveryService(s3, os, properties, JSON);
        downloader = new DownloadService(s3, os, properties, _ -> fail("Unexpected retry wait"));
        ApplicationContext spring = mock(ApplicationContext.class);
        when(spring.getBean(DiscoveryService.class)).thenReturn(discovery);
        when(spring.getBean(DownloadService.class)).thenReturn(downloader);
        try (var application = mockStatic(AcquisitionApplication.class)) {
            application.when(AcquisitionApplication::startContext).thenReturn(spring);
            handler = new Handler();
        }
    }

    @Test
    void fullDownloadsAllFilesInOrderAndPublishesTheManifestLast() throws Exception {
        stubFileDownloads();

        assertComplete(invokeFull());

        assertEquals(DOWNLOAD_ORDER.stream().map(FullDownloadAcceptanceTest::downloadUrl).toList(), fileGets);
        assertEquals(IntStream.range(0, FILE_COUNT).boxed().toList(), completedFilesAtGet,
                "Each file must finish before the next GET");
        assertPublishedRelease();

        ArgumentCaptor<Consumer<CreateMultipartUploadRequest.Builder>> uploads = ArgumentCaptor.captor();
        verify(s3, times(FILE_COUNT)).createMultipartUpload(uploads.capture());
        for (var upload : uploads.getAllValues()) {
            var builder = CreateMultipartUploadRequest.builder();
            upload.accept(builder);
            assertEquals(LANDING_BUCKET, builder.build().bucket());
        }
    }

    @Test
    void hardTimeoutWithAStagedPartRestartsOnlyTheUnfinishedFile() throws Exception {
        stubFileDownloads();
        String unfinishedKey = DOWNLOADS_PREFIX + LAST_FILE;
        var timeoutPending = new AtomicBoolean(true);
        doAnswer(call -> {
            Consumer<UploadPartRequest.Builder> customise = call.getArgument(0);
            var builder = UploadPartRequest.builder();
            customise.accept(builder);
            var request = builder.build();
            try (var delegate = storage.client()) {
                var response = delegate.uploadPart(request, call.getArgument(1, RequestBody.class));
                if (request.key().equals(unfinishedKey) && timeoutPending.getAndSet(false)) {
                    // S3 accepted a part, but the runtime cannot complete or abort the upload.
                    throw new SimulatedHardTimeout();
                }
                return response;
            }
        }).when(s3).uploadPart(ArgumentMatchers.<Consumer<UploadPartRequest.Builder>>any(), any(RequestBody.class));

        assertThrows(SimulatedHardTimeout.class, this::invokeFull);

        assertEquals(FILE_COUNT - 1, storage.completedKeys.size());
        assertEquals(0, storage.abortedUploads);
        assertEquals(1, storage.uploads.size());
        var orphanedUploadId = storage.uploads.keySet().iterator().next();
        var orphanedUpload = storage.uploads.get(orphanedUploadId);
        assertEquals(unfinishedKey, orphanedUpload.key());
        assertArrayEquals(fileBodies.get(downloadUrl(LAST_FILE)), orphanedUpload.parts().get(1));
        assertFalse(storage.objects.containsKey(unfinishedKey));
        assertFalse(storage.objects.containsKey(MANIFEST_KEY));

        String freshUrl = downloadUrl(LAST_FILE) + "&retry=2";
        fileBodies.put(freshUrl, fileBody(downloadUrl(LAST_FILE)));
        for (var file : versionResponse.withArray("downloads")) {
            if (LAST_FILE.equals(file.path("fileName").asText())) {
                ((ObjectNode) file).put("url", freshUrl);
            }
        }
        fileGets.clear();
        startHandler();
        assertComplete(invokeFull());

        assertEquals(List.of(freshUrl), fileGets);
        assertEquals(FILE_COUNT + 1, storage.uploadCounter, "The file must start a new upload");
        assertEquals(Map.of(orphanedUploadId, orphanedUpload), storage.uploads);
        assertPublishedRelease();
        verify(os, times(2)).json(VERSION_URL);
    }

    @Test
    void timeGuardStopsBeforeTheLastFileAndTheNextFullCompletesIt() throws Exception {
        stubFileDownloads();
        Context context = mock(Context.class);
        when(context.getRemainingTimeInMillis())
                .thenAnswer(_ -> fileGets.size() < FILE_COUNT - 1 ? RUN_MILLIS : 50_000);

        var stopped = handler.handleRequest(FULL_REQUEST, context);

        assertEquals(new DownloadResponse(Status.IN_PROGRESS, SupplyType.FULL, MONTHLY, null, VERSION,
                11, 1, List.of(new FailedFile(LAST_FILE, false, "Time guard: not enough time left"))), stopped);
        assertEquals(FILE_COUNT - 1, fileGets.size());
        assertFalse(storage.objects.containsKey(MANIFEST_KEY));
        assertTrue(storage.uploads.isEmpty());

        fileGets.clear();
        assertComplete(invokeFull());

        assertEquals(List.of(downloadUrl(LAST_FILE)), fileGets);
        assertPublishedRelease();
    }

    @ParameterizedTest(name = "FULL first: {0}")
    @ValueSource(booleans = {true, false})
    void fullAndTheSharedMonthlyPathLeaveTheSameFilesAndManifest(boolean fullFirst) throws Exception {
        stubFileDownloads();

        assertComplete(invokePath(fullFirst));
        byte[] firstManifest = assertPublishedRelease();
        var firstKeys = new HashSet<>(storage.objects.keySet());
        fileGets.clear();

        assertComplete(invokePath(!fullFirst));

        assertTrue(fileGets.isEmpty(), "The second run must not stream any present file");
        assertEquals(FILE_COUNT, storage.uploadCounter);
        assertEquals(firstKeys, storage.objects.keySet());
        assertSame(firstManifest, assertPublishedRelease(), "The stored manifest must not be replaced");

        var requests = ArgumentCaptor.forClass(PutObjectRequest.class);
        var bodies = ArgumentCaptor.forClass(RequestBody.class);
        // The second conditional PUT gets a 412. Check the bytes it would have written as well.
        verify(s3, times(2)).putObject(requests.capture(), bodies.capture());
        for (var request : requests.getAllValues()) {
            assertEquals(LANDING_BUCKET, request.bucket());
            assertEquals(MANIFEST_KEY, request.key());
            assertEquals("*", request.ifNoneMatch());
        }
        var firstReleaseId = ReleaseManifest.read(JSON.readTree(firstManifest)).id();
        for (var body : bodies.getAllValues()) {
            try (var stream = body.contentStreamProvider().newStream()) {
                byte[] candidate = stream.readAllBytes();
                assertEquals(firstReleaseId, ReleaseManifest.read(JSON.readTree(candidate)).id());
                assertArrayEquals(firstManifest, candidate);
            }
        }
        // Summary inspection is separate from streaming a Landing file.
        verify(os, times(2)).json(VERSION_URL);
    }

    @Test
    void fullOfAVersionMissingOneOfTheSixDatasetsNeedsAttention() throws Exception {
        var downloads = versionResponse.withArray("downloads");
        for (int i = downloads.size() - 1; i >= 0; i--) {
            String name = downloads.get(i).path("fileName").asText();
            if (name.equals(LAST_DATASET + ".zip") || name.equals(LAST_FILE)) {
                downloads.remove(i);
            }
        }

        assertEquals(new DownloadResponse(Status.NEEDS_ATTENTION, SupplyType.FULL, MONTHLY,
                "DATASET_MISSING", VERSION, 0, 0, List.of()), invokeFull());
        // The missing dataset must be reported before any summary GET or file download.
        verify(os, only()).json(VERSION_URL);
        verifyNoInteractions(s3);
    }

    private DownloadResponse invokeFull() {
        return handler.handleRequest(FULL_REQUEST, TestContext.withRemainingMillis(RUN_MILLIS));
    }

    private DownloadResponse invokePath(boolean full) throws Exception {
        if (full) {
            return invokeFull();
        }
        // Stand in for a scheduled run that has already selected this version. ALS-153 owns
        // the scheduled entry point and cursor handling. This exercises the shared downloader.
        return downloader.download(discovery.discover(FULL_REQUEST), TestContext.withRemainingMillis(RUN_MILLIS));
    }

    private void stubVersionAndSummaries() throws Exception {
        try (var input = getClass().getResourceAsStream("/OsData/Full/monthly-version-158437.json")) {
            versionResponse = (ObjectNode) JSON.readTree(Objects.requireNonNull(input));
        }
        for (var file : versionResponse.withArray("downloads")) {
            String name = file.path("fileName").asText();
            byte[] body = name.endsWith(SUMMARY_SUFFIX)
                    ? orderSummary(name.substring(0, name.length() - SUMMARY_SUFFIX.length()))
                    : ("Synthetic ZIP bytes for " + name).getBytes(UTF_8);
            String url = downloadUrl(name);
            fileBodies.put(url, body);
            ((ObjectNode) file).put("url", url).put("size", body.length).put("md5",
                    HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(body)));
        }
        when(os.json(anyString())).thenAnswer(call -> {
            String url = call.getArgument(0);
            return VERSION_URL.equals(url) ? versionResponse : JSON.readTree(fileBody(url));
        });
    }

    private void stubFileDownloads() throws Exception {
        when(os.download(anyString())).thenAnswer(call -> {
            String url = call.getArgument(0);
            completedFilesAtGet.add(storage.completedKeys.size());
            fileGets.add(url);
            return new ByteArrayInputStream(fileBody(url));
        });
    }

    private byte[] fileBody(String url) {
        byte[] body = fileBodies.get(url);
        assertNotNull(body, "Unexpected OS file URL: " + url);
        return body;
    }

    private static String downloadUrl(String fileName) {
        return VERSION_URL + "/downloads?fileName=" + fileName;
    }

    private static byte[] orderSummary(String dataset) {
        return """
                {
                  "featureName" : "%s",
                  "crs" : "http://www.opengis.net/def/crs/EPSG/0/%s",
                  "schemaVersion" : "%s",
                  "validToDate" : "2026-12-01",
                  "recordCount" : 1
                }
                """.formatted(dataset.replace('_', '-'), dataset.contains("_isl_") ? "4258" : "27700",
                dataset.endsWith("royalmailaddress") ? "2.0" : "3.0").getBytes(UTF_8);
    }

    private static void assertComplete(DownloadResponse response) {
        assertEquals(new DownloadResponse(Status.COMPLETE, SupplyType.FULL, MONTHLY, null, VERSION,
                FILE_COUNT, 0, List.of()), response);
    }

    private byte[] assertPublishedRelease() throws Exception {
        var fileKeys = DOWNLOAD_ORDER.stream().map(file -> DOWNLOADS_PREFIX + file).toList();
        assertEquals(fileKeys, storage.completedKeys);
        var expectedKeys = new HashSet<>(fileKeys);
        expectedKeys.add(MANIFEST_KEY);
        var releaseKeys = new HashSet<>(storage.objects.keySet());
        releaseKeys.removeAll(CURSORS.keySet());
        // Shared StreamingS3 also writes legacy checksum evidence to the Landing bucket.
        fileKeys.stream().map(KeyLayout::checksumKey).forEach(releaseKeys::remove);
        assertEquals(expectedKeys, releaseKeys);
        assertEquals(MANIFEST_KEY, new ArrayList<>(storage.objects.keySet()).getLast());
        for (String file : DOWNLOAD_ORDER) {
            assertArrayEquals(fileBody(downloadUrl(file)), storage.objects.get(DOWNLOADS_PREFIX + file), file);
        }
        CURSORS.forEach((key, cursor) -> assertArrayEquals(cursor.getBytes(UTF_8), storage.objects.get(key)));
        verify(s3, never()).getObject(any(GetObjectRequest.class));
        verify(s3, never()).getObject(ArgumentMatchers.<Consumer<GetObjectRequest.Builder>>any());
        verify(s3, never()).headObject(argThat((HeadObjectRequest request) -> request.key().startsWith(CURSOR_PREFIX)));
        verify(s3, never()).putObject(argThat((PutObjectRequest request) -> request.key().startsWith(CURSOR_PREFIX)),
                any(RequestBody.class));
        byte[] manifest = storage.objects.get(MANIFEST_KEY);
        assertFalse(JSON.readTree(manifest).has("previous"));
        return manifest;
    }

    private static final class SimulatedHardTimeout extends Error {
        @Serial private static final long serialVersionUID = 1L;
    }
}
