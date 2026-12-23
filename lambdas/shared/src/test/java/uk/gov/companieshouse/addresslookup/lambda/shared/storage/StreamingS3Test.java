package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

final class StreamingS3Test {
    private static final String BUCKET = "bucket";
    private static final String KEY = "key";

    @Test
    void uploadsObjectAndStoresChecksumEvidence() throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "new-version");
        when(s3.putObject(any(Consumer.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());

        byte[] csv = "csv".getBytes(StandardCharsets.UTF_8);
        var uploaded =
                new StreamingS3(s3, () -> 900_000)
                        .putIdempotent(new ByteArrayInputStream(csv), BUCKET, KEY, 100);

        assertEquals(KEY, uploaded.key());
        assertEquals("new-version", uploaded.version());
        assertEquals(
                HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(csv)), uploaded.md5());
        assertEquals(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(csv)),
                uploaded.sha256());
        assertEquals(csv.length, uploaded.bytes());
        verify(s3).putObject(any(Consumer.class), any(RequestBody.class));
    }

    @Test
    void rejectsChecksumMismatchAndAbortsMultipartUpload() throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "new-version");

        var upload = new StreamingS3(s3, () -> 900_000);
        var source = new ByteArrayInputStream("csv".getBytes(StandardCharsets.UTF_8));

        var failure =
                assertThrows(
                        StreamingS3.ChecksumMismatchException.class,
                        () -> upload.putOverwriteWithProgress(
                                source, BUCKET, KEY, 100,
                                new StreamingS3.OverwriteOptions("incorrect", null, null), null));

        assertTrue(failure.getMessage().contains("OS MD5 checksum mismatch"));
        verify(s3).abortMultipartUpload(any(Consumer.class));
        verify(s3, never()).completeMultipartUpload(any(Consumer.class));
    }

    @Test
    void completesOverwriteWhenSizeAndMd5Match() throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "new-version");
        byte[] zip = "abc".getBytes(StandardCharsets.UTF_8);
        String md5 = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(zip));
        var source = new ByteArrayInputStream(zip);
        var upload = new StreamingS3(s3, () -> 900_000, new ReleaseStore(s3), 2);

        var uploaded = upload.putOverwriteWithProgress(source, BUCKET, KEY, 100,
                new StreamingS3.OverwriteOptions(md5, (long) zip.length, "retention=download"), null);

        assertEquals(zip.length, uploaded.bytes());
        assertEquals(md5, uploaded.md5());
        verify(s3).completeMultipartUpload(any(Consumer.class));
        verify(s3).putObject(any(Consumer.class), any(RequestBody.class));
        verify(s3, never()).abortMultipartUpload(any(Consumer.class));
    }

    @Test
    void overwriteWithProgressUploadsPartsConcurrentlyAndVerifiesSizeAndMd5() throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "new-version");
        byte[] zip = "abcde".getBytes(StandardCharsets.UTF_8);
        String md5 = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(zip));
        var progress = new ArrayList<StreamingS3.PartProgress>();
        var upload = new StreamingS3(s3, () -> 900_000, new ReleaseStore(s3), 2);

        var uploaded = upload.putOverwriteWithProgress(new ByteArrayInputStream(zip), BUCKET, KEY, 100,
                new StreamingS3.OverwriteOptions(md5, (long) zip.length, "retention=download"), progress::add);

        assertEquals(zip.length, uploaded.bytes());
        assertEquals(md5, uploaded.md5());
        assertEquals(List.of(1, 2, 3), progress.stream().map(StreamingS3.PartProgress::partNumber).toList());
        verify(s3, times(3)).uploadPart(any(Consumer.class), any(RequestBody.class));
        verify(s3).completeMultipartUpload(any(Consumer.class));
        verify(s3, never()).abortMultipartUpload(any(Consumer.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ab", "abcd"})
    void sizeMismatchAbortsBeforeCompletionEvenWhenMd5Matches(String content) throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "unused");
        byte[] zip = content.getBytes(StandardCharsets.UTF_8);
        String md5 = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(zip));
        var source = new ByteArrayInputStream(zip);
        var upload = new StreamingS3(s3, () -> 900_000, new ReleaseStore(s3), 2);

        var failure = assertThrows(StreamingS3.SizeMismatchException.class,
                () -> upload.putOverwriteWithProgress(source, BUCKET, KEY, 100,
                        new StreamingS3.OverwriteOptions(md5, 3L, "retention=download"), null));

        assertEquals("SIZE_MISMATCH: expectedBytes=3 actualBytes=" + zip.length,
                failure.getMessage());
        verify(s3).abortMultipartUpload(any(Consumer.class));
        verify(s3, never()).completeMultipartUpload(any(Consumer.class));
        verify(s3, never()).putObject(any(Consumer.class), any(RequestBody.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void pipelinedOverwriteAbortsWhenSizeOrMd5Differs(boolean wrongSize) throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "unused");
        byte[] zip = "abcde".getBytes(StandardCharsets.UTF_8);
        String md5 = wrongSize ? HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(zip)) : "incorrect";
        long size = wrongSize ? 4L : zip.length;
        var upload = new StreamingS3(s3, () -> 900_000, new ReleaseStore(s3), 2);

        Class<? extends Exception> expected =
                wrongSize ? StreamingS3.SizeMismatchException.class : StreamingS3.ChecksumMismatchException.class;

        assertThrows(
                expected,
                () -> upload.putOverwriteWithProgress(
                        new ByteArrayInputStream(zip), BUCKET, KEY, 100,
                        new StreamingS3.OverwriteOptions(md5, size, null), part -> {}));

        verify(s3, times(3)).uploadPart(any(Consumer.class), any(RequestBody.class));
        verify(s3).abortMultipartUpload(any(Consumer.class));
        verify(s3, never()).completeMultipartUpload(any(Consumer.class));
        verify(s3, never()).putObject(any(Consumer.class), any(RequestBody.class));
    }

    @Test
    void matchingSizeDoesNotBypassMd5Verification() {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "unused");
        var source = new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8));
        var upload = new StreamingS3(s3, () -> 900_000, new ReleaseStore(s3), 2);

        assertThrows(StreamingS3.ChecksumMismatchException.class,
                () -> upload.putOverwriteWithProgress(source, BUCKET, KEY, 100,
                        new StreamingS3.OverwriteOptions("incorrect", 3L, "retention=download"), null));

        verify(s3).abortMultipartUpload(any(Consumer.class));
        verify(s3, never()).completeMultipartUpload(any(Consumer.class));
        verify(s3, never()).putObject(any(Consumer.class), any(RequestBody.class));
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void rejectsInvalidExpectedSizeBeforeStartingUpload(long expectedSizeBytes) {
        var s3 = mock(S3Client.class);
        var source = new ByteArrayInputStream(new byte[]{1});
        var upload = new StreamingS3(s3, () -> 900_000);

        var overwriteOptions = new StreamingS3.OverwriteOptions(null, expectedSizeBytes, null);
        assertThrows(IllegalArgumentException.class,
                () -> upload.putOverwriteWithProgress(source, BUCKET, KEY, 100, overwriteOptions, null));

        verify(s3, never()).createMultipartUpload(any(Consumer.class));
    }

    @Test
    void rejectsEmptyObjectAndAbortsMultipartUpload() throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "new-version");

        var upload = new StreamingS3(s3, () -> 900_000);
        var source = new ByteArrayInputStream(new byte[0]);

        var failure =
                assertThrows(
                        IllegalArgumentException.class, () -> upload.putIdempotent(source, BUCKET, KEY, 100));

        assertEquals("Empty object", failure.getMessage());
        verify(s3).abortMultipartUpload(any(Consumer.class));
    }

    @Test
    void rejectsBufferPoolLargerThanHalfTheHeap() {
        long mb = 1024 * 1024;
        UploadSettings.checkBufferBudget(32 * mb, 8, 2048 * mb);
        assertThrows(
                RuntimeException.class, () -> UploadSettings.checkBufferBudget(256 * mb, 16, 8192 * mb));
    }

    @Test
    void sharesOneDeadlineAcrossUploadAndDigestWaits() throws Exception {
        var requestedNanos = new ArrayList<Long>();
        var slowUpload =
                new CompletableFuture<String>() {
                    @Override
                    public String get(long timeout, TimeUnit unit) {
                        requestedNanos.add(unit.toNanos(timeout));
                        var until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
                        while (System.nanoTime() < until) {
                            LockSupport.parkNanos(1_000_000);
                        }
                        return "part";
                    }
                };
        var digest =
                new CompletableFuture<Void>() {
                    @Override
                    public Void get(long timeout, TimeUnit unit) {
                        requestedNanos.add(unit.toNanos(timeout));
                        return null;
                    }
                };

        assertEquals("part", PipelinedPartStreamer.awaitAll(1_000, slowUpload, digest, digest));

        assertEquals(TimeUnit.MILLISECONDS.toNanos(1_000), requestedNanos.getFirst());
        assertTrue(requestedNanos.get(1) <= TimeUnit.MILLISECONDS.toNanos(900));
        assertTrue(requestedNanos.get(2) <= requestedNanos.get(1));
    }

    @Test
    void rejectsUploadWhenLambdaDeadlineIsNear() throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "new-version");

        var upload = new StreamingS3(s3, () -> 30_000);
        var source = new ByteArrayInputStream(new byte[]{1});

        var failure =
                assertThrows(
                        StreamingS3.DeadlineApproachingException.class,
                        () -> upload.putIdempotent(source, BUCKET, KEY, 100));

        assertEquals("Lambda deadline approaching; retry with a new object key", failure.getMessage());
        verify(s3).abortMultipartUpload(any(Consumer.class));
    }

    @Test
    void reusesExistingObjectWhenChecksumsMatch() throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "unused");
        when(s3.completeMultipartUpload(any(Consumer.class)))
                .thenThrow(S3Exception.builder().statusCode(412).build());
        when(s3.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().versionId("existing-version").build());
        when(s3.putObject(any(Consumer.class), any(RequestBody.class)))
                .thenThrow(S3Exception.builder().statusCode(412).build());
        byte[] csv = "csv".getBytes(StandardCharsets.UTF_8);
        String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(csv));
        String md5 = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(csv));
        String checksumKey = StreamingS3.checksumKey(KEY);
        String evidence =
                "{\"bucket\":\"bucket\",\"key\":\"key\",\"versionId\":\"existing-version\","
                        + "\"md5\":\""
                        + md5
                        + "\",\"sha256\":\""
                        + sha256
                        + "\",\"bytes\":3}";
        when(s3.getObject(any(GetObjectRequest.class)))
                .thenReturn(response(csv), response(evidence.getBytes(StandardCharsets.UTF_8)));
        when(s3.listObjectsV2(any(software.amazon.awssdk.services.s3.model.ListObjectsV2Request.class)))
                .thenReturn(
                        ListObjectsV2Response.builder()
                                .contents(S3Object.builder().key(checksumKey).build())
                                .build());

        var uploaded =
                new StreamingS3(s3, () -> 900_000)
                        .putIdempotent(new ByteArrayInputStream(csv), BUCKET, KEY, 100);

        assertEquals("existing-version", uploaded.version());
        verify(s3).abortMultipartUpload(any(Consumer.class));
        verify(s3).putObject(any(Consumer.class), any(RequestBody.class));
    }

    @Test
    void wrapsFailureReadingAnExistingObject() {
        var s3 = mock(S3Client.class);
        when(s3.createMultipartUpload(any(Consumer.class)))
                .thenReturn(CreateMultipartUploadResponse.builder().uploadId("upload-id").build());
        when(s3.uploadPart(any(Consumer.class), any(RequestBody.class)))
                .thenReturn(UploadPartResponse.builder().eTag("etag").build());
        when(s3.completeMultipartUpload(any(Consumer.class)))
                .thenThrow(S3Exception.builder().statusCode(412).build());
        when(s3.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().versionId("existing-version").build());
        var readFailure = new IOException("read failed");
        InputStream failingStream =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw readFailure;
                    }
                };
        when(s3.getObject(any(GetObjectRequest.class)))
                .thenReturn(
                        new ResponseInputStream<>(
                                GetObjectResponse.builder().build(), AbortableInputStream.create(failingStream)));
        var upload = new StreamingS3(s3, () -> 900_000);
        var source = new ByteArrayInputStream("csv".getBytes(StandardCharsets.UTF_8));

        var failure =
                assertThrows(
                        StreamingS3.ExistingObjectVerificationException.class,
                        () -> upload.putIdempotent(source, "bucket", "key", 100));

        assertEquals("Could not verify existing extracted CSV", failure.getMessage());
        assertInstanceOf(IOException.class, failure.getCause());
        assertEquals(readFailure, failure.getCause());
    }

    @Test
    void splitsObjectIntoBoundedPartsAndAcceptsMatchingMd5() throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "new-version");
        when(s3.putObject(any(Consumer.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());
        byte[] csv = "abcde".getBytes(StandardCharsets.UTF_8);
        String md5 = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(csv));

        var uploaded =
                new StreamingS3(s3, () -> 900_000, new ReleaseStore(s3), 2)
                        .putOverwriteWithProgress(
                                new ByteArrayInputStream(csv), BUCKET, KEY, 100,
                                new StreamingS3.OverwriteOptions(md5, null, null), null);

        assertEquals(5, uploaded.bytes());
        verify(s3, times(3)).uploadPart(any(Consumer.class), any(RequestBody.class));
    }

    @Test
    void reportsCumulativeReadDigestAndUploadTimeAfterEachPart() throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "new-version");
        when(s3.putObject(any(Consumer.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());
        var progress = new ArrayList<StreamingS3.PartProgress>();

        new StreamingS3(s3, () -> 900_000, new ReleaseStore(s3), 2)
                .putIdempotentWithProgress(
                        new ByteArrayInputStream("abcde".getBytes(StandardCharsets.UTF_8)),
                        BUCKET,
                        KEY,
                        100,
                        progress::add);

        assertEquals(3, progress.size());
        assertEquals(2, progress.get(0).bytes());
        assertEquals(4, progress.get(1).bytes());
        assertEquals(5, progress.get(2).bytes());
        for (int i = 0; i < progress.size(); i++) {
            assertEquals(i + 1, progress.get(i).partNumber());
            assertTrue(progress.get(i).readNanos() >= 0);
            assertTrue(progress.get(i).digestNanos() >= 0);
            assertTrue(progress.get(i).uploadNanos() >= 0);
            assertTrue(progress.get(i).elapsedNanos() >= 0);
        }
    }

    @Test
    void pipelinedDigestsMatchWholeContentAcrossManyParts() throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "new-version");
        when(s3.putObject(any(Consumer.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());
        byte[] content = new byte[10_000];
        for (int i = 0; i < content.length; i++)
            content[i] = (byte) (i * 31);

        var uploaded =
                new StreamingS3(s3, () -> 900_000, new ReleaseStore(s3), 7)
                        .putIdempotentWithProgress(
                                new ByteArrayInputStream(content), BUCKET, KEY, 100_000, progress -> {});

        assertEquals(
                java.util.HexFormat.of()
                        .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content)),
                uploaded.sha256());
        assertEquals(
                java.util.HexFormat.of()
                        .formatHex(java.security.MessageDigest.getInstance("MD5").digest(content)),
                uploaded.md5());
    }

    @Test
    void uploadsPartsConcurrentlyButCompletesInPartOrder() throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "new-version");
        when(s3.putObject(any(Consumer.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());
        var started = new CountDownLatch(5);
        var release = new CountDownLatch(1);
        var active = new AtomicInteger();
        var maximum = new AtomicInteger();
        doAnswer(
                invocation -> {
                    var builder = UploadPartRequest.builder();
                    invocation.<Consumer<UploadPartRequest.Builder>>getArgument(0).accept(builder);
                    int current = active.incrementAndGet();
                    maximum.accumulateAndGet(current, Math::max);
                    started.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Timed out waiting for other parts");
                        }
                        return UploadPartResponse.builder()
                                .eTag("part-" + builder.build().partNumber())
                                .build();
                    } finally {
                        active.decrementAndGet();
                    }
                })
                .when(s3)
                .uploadPart(any(Consumer.class), any(RequestBody.class));

        try (var worker = Executors.newSingleThreadExecutor();
                var _ = (AutoCloseable) () -> {
                    release.countDown();
                    worker.shutdownNow();
                }) {
            var progress = new ArrayList<StreamingS3.PartProgress>();
            var future =
                    worker.submit(() -> new StreamingS3(s3, () -> 900_000, new ReleaseStore(s3), 2)
                            .putIdempotentWithProgress(
                                    new ByteArrayInputStream("abcdefghij".getBytes(StandardCharsets.UTF_8)),
                                    BUCKET,
                                    KEY,
                                    100,
                                    progress::add));
            assertTrue(started.await(5, TimeUnit.SECONDS), "all five parts should overlap");
            assertEquals(5, maximum.get());
            release.countDown();
            assertEquals(10, future.get(5, TimeUnit.SECONDS).bytes());
            assertEquals(5, progress.size());
            for (int i = 0; i < progress.size(); i++) {
                assertEquals(i + 1, progress.get(i).partNumber());
            }
            var complete = ArgumentCaptor.forClass(Consumer.class);
            verify(s3).completeMultipartUpload(complete.capture());
            var request = CompleteMultipartUploadRequest.builder();
            ((Consumer<CompleteMultipartUploadRequest.Builder>) complete.getValue()).accept(request);
            assertEquals(
                    java.util.List.of("part-1", "part-2", "part-3", "part-4", "part-5"),
                    request.build().multipartUpload().parts().stream()
                            .map(software.amazon.awssdk.services.s3.model.CompletedPart::eTag)
                            .toList());
        }
    }

    @Test
    void abortsConcurrentUploadWhenAnyPartFails() throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "unused");
        var secondStarted = new CountDownLatch(1);
        var secondCancelled = new CountDownLatch(1);
        var failure = S3Exception.builder().statusCode(503).message("part failed").build();
        doAnswer(
                invocation -> {
                    var builder = UploadPartRequest.builder();
                    invocation.<Consumer<UploadPartRequest.Builder>>getArgument(0).accept(builder);
                    if (builder.build().partNumber() == 1) {
                        assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
                        throw failure;
                    }
                    secondStarted.countDown();
                    try {
                        new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException _) {
                        secondCancelled.countDown();
                        Thread.currentThread().interrupt();
                    }
                    return UploadPartResponse.builder().eTag("part-2").build();
                })
                .when(s3)
                .uploadPart(any(Consumer.class), any(RequestBody.class));

        var upload = new StreamingS3(s3, () -> 900_000, new ReleaseStore(s3), 2);
        var source = new ByteArrayInputStream("abcd".getBytes(StandardCharsets.UTF_8));
        var thrown =
                assertThrows(
                        S3Exception.class,
                        () -> upload.putIdempotentWithProgress(source, BUCKET, KEY, 100, progress -> {}));
        assertSame(failure, thrown);
        assertTrue(secondCancelled.await(5, TimeUnit.SECONDS));
        verify(s3).abortMultipartUpload(any(Consumer.class));
        verify(s3, never()).completeMultipartUpload(any(Consumer.class));
    }

    @Test
    void rejectsObjectExceedingStreamingBudget() {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "new-version");

        var upload = new StreamingS3(s3, () -> 900_000);
        var source = new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8));

        var failure =
                assertThrows(
                        IllegalArgumentException.class, () -> upload.putIdempotent(source, BUCKET, KEY, 2));

        assertEquals("Object exceeds configured streaming budget", failure.getMessage());
        verify(s3).abortMultipartUpload(any(Consumer.class));
    }

    @Test
    void rejectsUploadWhenVersioningIsDisabled() {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "null");

        var upload = new StreamingS3(s3, () -> 900_000);
        var source = new ByteArrayInputStream("csv".getBytes(StandardCharsets.UTF_8));

        var failure =
                assertThrows(
                        IllegalArgumentException.class, () -> upload.putIdempotent(source, BUCKET, KEY, 100));

        assertEquals("S3 versioning must be enabled", failure.getMessage());
    }

    @Test
    void rethrowsUnexpectedCompleteFailureEvenForIdempotentUpload() {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "unused");
        var serverError = S3Exception.builder().statusCode(500).build();
        when(s3.completeMultipartUpload(any(Consumer.class))).thenThrow(serverError);

        var upload = new StreamingS3(s3, () -> 900_000);
        var source = new ByteArrayInputStream("csv".getBytes(StandardCharsets.UTF_8));

        var thrown =
                assertThrows(S3Exception.class, () -> upload.putIdempotent(source, BUCKET, KEY, 100));

        assertSame(serverError, thrown);
        verify(s3, never()).headObject(any(HeadObjectRequest.class));
    }

    @Test
    void rethrowsUnexpectedEvidenceWriteFailure() {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "new-version");
        var serverError = S3Exception.builder().statusCode(500).build();
        when(s3.putObject(any(Consumer.class), any(RequestBody.class))).thenThrow(serverError);

        var upload = new StreamingS3(s3, () -> 900_000);
        var source = new ByteArrayInputStream("csv".getBytes(StandardCharsets.UTF_8));

        var thrown =
                assertThrows(S3Exception.class, () -> upload.putIdempotent(source, BUCKET, KEY, 100));

        assertSame(serverError, thrown);
    }

    @Test
    void originalFailureSurvivesAbortCleanupFailure() {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "new-version");
        when(s3.abortMultipartUpload(any(Consumer.class)))
                .thenThrow(new IllegalStateException("abort"));

        var upload = new StreamingS3(s3, () -> 900_000);
        var source = new ByteArrayInputStream(new byte[0]);

        var failure =
                assertThrows(
                        IllegalArgumentException.class, () -> upload.putIdempotent(source, BUCKET, KEY, 100));

        assertEquals("Empty object", failure.getMessage());
    }

    @Test
    void rejectsUploadWhenVersionIdIsMissing() {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, null);

        var upload = new StreamingS3(s3, () -> 900_000);
        var source = new ByteArrayInputStream("csv".getBytes(StandardCharsets.UTF_8));

        assertThrows(
                IllegalArgumentException.class, () -> upload.putIdempotent(source, BUCKET, KEY, 100));
    }

    @Test
    void rejectsObjectExceedingMaximumPartCount() {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "new-version");

        var upload = new StreamingS3(s3, () -> 900_000, new ReleaseStore(s3), 1);
        var source = new ByteArrayInputStream(new byte[10_001]);

        var failure =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> upload.putIdempotent(source, BUCKET, KEY, Long.MAX_VALUE));

        assertEquals("Object exceeds configured streaming budget", failure.getMessage());
    }

    @Test
    void keepsInterruptFlagWhenCancelledWhileStoppingUploadWorkers() {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "new-version");
        var failure = new IOException("source failed");
        InputStream source =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        Thread.currentThread().interrupt();
                        throw failure;
                    }

                    @Override
                    public int read(byte[] buffer, int offset, int length) throws IOException {
                        return read();
                    }
                };

        var upload = new StreamingS3(s3, () -> 900_000, new ReleaseStore(s3), 1);

        var thrown = assertThrows(IOException.class, () -> upload.putIdempotent(source, BUCKET, KEY, 100));

        assertSame(failure, thrown);
        assertTrue(Thread.currentThread().isInterrupted());
    }

    @AfterEach
    void clearInterruptFlag() {
        Thread.interrupted();
    }

    @Test
    void addressesEveryS3RequestToTheTargetObject() throws Exception {
        var s3 = mock(S3Client.class);
        var create = ArgumentCaptor.forClass(Consumer.class);
        var part = ArgumentCaptor.forClass(Consumer.class);
        var complete = ArgumentCaptor.forClass(Consumer.class);
        var evidence = ArgumentCaptor.forClass(Consumer.class);
        var abort = ArgumentCaptor.forClass(Consumer.class);
        when(s3.createMultipartUpload(create.capture()))
                .thenReturn(CreateMultipartUploadResponse.builder().uploadId("upload-id").build());
        when(s3.uploadPart(part.capture(), any(RequestBody.class)))
                .thenReturn(UploadPartResponse.builder().eTag("etag").build());
        when(s3.completeMultipartUpload(complete.capture()))
                .thenReturn(CompleteMultipartUploadResponse.builder().versionId("v1").build());
        when(s3.putObject(evidence.capture(), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());
        new StreamingS3(s3, () -> 900_000)
                .putIdempotent(new ByteArrayInputStream(new byte[]{1}), BUCKET, KEY, 100);

        var createRequest = CreateMultipartUploadRequest.builder();
        create.getValue().accept(createRequest);
        var partRequest = UploadPartRequest.builder();
        part.getValue().accept(partRequest);
        var completeRequest = CompleteMultipartUploadRequest.builder();
        complete.getValue().accept(completeRequest);
        var evidenceRequest = PutObjectRequest.builder();
        evidence.getValue().accept(evidenceRequest);

        assertEquals(KEY, createRequest.build().key());
        assertNull(createRequest.build().tagging());
        assertTrue(createRequest.build().metadata().isEmpty());
        assertEquals("upload-id", partRequest.build().uploadId());
        assertEquals(1, partRequest.build().partNumber());
        assertEquals("*", completeRequest.build().ifNoneMatch());
        assertEquals(StreamingS3.checksumKey(KEY), evidenceRequest.build().key());

        var failing = mock(S3Client.class);
        stubMultipartUpload(failing, "v1");
        when(failing.abortMultipartUpload(abort.capture()))
                .thenReturn(AbortMultipartUploadResponse.builder().build());
        var streaming = new StreamingS3(failing, () -> 900_000);
        var empty = new ByteArrayInputStream(new byte[0]);
        assertThrows(
                IllegalArgumentException.class, () -> streaming.putIdempotent(empty, BUCKET, KEY, 100));
        var abortRequest = AbortMultipartUploadRequest.builder();
        abort.getValue().accept(abortRequest);
        assertEquals("upload-id", abortRequest.build().uploadId());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void overwriteUploadTagsObjectAndWritesUnconditionally(boolean pipelined) throws Exception {
        var s3 = mock(S3Client.class);
        var create = ArgumentCaptor.forClass(Consumer.class);
        var complete = ArgumentCaptor.forClass(Consumer.class);
        var evidence = ArgumentCaptor.forClass(Consumer.class);
        stubMultipartUpload(s3, "v2");
        when(s3.createMultipartUpload(create.capture()))
                .thenReturn(CreateMultipartUploadResponse.builder().uploadId("upload-id").build());
        when(s3.completeMultipartUpload(complete.capture()))
                .thenReturn(CompleteMultipartUploadResponse.builder().versionId("v2").build());
        when(s3.putObject(evidence.capture(), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());
        byte[] zip = "zip".getBytes(StandardCharsets.UTF_8);
        String md5 = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(zip));

        var uploaded =
                new StreamingS3(s3, () -> 900_000)
                        .putOverwriteWithProgress(
                                new ByteArrayInputStream(zip),
                                BUCKET,
                                KEY,
                                100,
                                new StreamingS3.OverwriteOptions(md5, null, "retention=download"),
                                pipelined ? part -> {} : null);

        assertEquals("v2", uploaded.version());
        assertEquals(md5, uploaded.md5());
        var createRequest = CreateMultipartUploadRequest.builder();
        create.getValue().accept(createRequest);
        assertEquals("retention=download", createRequest.build().tagging());
        assertEquals(Map.of(StreamingS3.MD5_METADATA_KEY, md5), createRequest.build().metadata());
        var completeRequest = CompleteMultipartUploadRequest.builder();
        complete.getValue().accept(completeRequest);
        assertNull(completeRequest.build().ifNoneMatch());
        var evidenceRequest = PutObjectRequest.builder();
        evidence.getValue().accept(evidenceRequest);
        assertNull(evidenceRequest.build().ifNoneMatch());
    }

    @Test
    void overwriteUploadWithoutSupplierChecksumSkipsVerification() throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "v3");
        when(s3.putObject(any(Consumer.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());

        var uploaded =
                new StreamingS3(s3, () -> 900_000)
                        .putOverwriteWithProgress(
                                new ByteArrayInputStream("zip".getBytes(StandardCharsets.UTF_8)),
                                BUCKET, KEY, 100,
                                new StreamingS3.OverwriteOptions(null, null, null), null);

        assertEquals("v3", uploaded.version());
        verify(s3, never()).abortMultipartUpload(any(Consumer.class));
    }

    @Test
    void recoveryUploadCompletesWhenBytesMatchRecordedChecksum() throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "v4");
        when(s3.putObject(any(Consumer.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());
        byte[] csv = "csv".getBytes(StandardCharsets.UTF_8);
        String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(csv));
        var progress = new ArrayList<StreamingS3.PartProgress>();

        var uploaded =
                new StreamingS3(s3, () -> 900_000)
                        .putRecoverMissingWithProgress(
                                new ByteArrayInputStream(csv),
                                BUCKET,
                                KEY,
                                100,
                                new StreamingS3.Recovery("v1", sha256, csv.length, false),
                                progress::add);

        assertEquals("v4", uploaded.version());
        assertEquals(sha256, uploaded.sha256());
        assertEquals(1, progress.size());
        assertEquals(csv.length, progress.get(0).bytes());
    }

    @Test
    void recoveryUploadAbortsWhenBytesDifferFromRecordedChecksum() throws Exception {
        var s3 = mock(S3Client.class);
        stubMultipartUpload(s3, "unused");
        var upload = new StreamingS3(s3, () -> 900_000);
        var source = new ByteArrayInputStream("csv".getBytes(StandardCharsets.UTF_8));
        var recovery = new StreamingS3.Recovery("v1", "0".repeat(64), 3, false);

        var failure =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> upload.putRecoverMissingWithProgress(source, BUCKET, KEY, 100, recovery, part -> {}));

        assertEquals("Recovered ZIP member differs from recorded checksum: " + KEY, failure.getMessage());
        verify(s3).abortMultipartUpload(any(Consumer.class));
        verify(s3, never()).completeMultipartUpload(any(Consumer.class));
    }

    private static void stubMultipartUpload(S3Client s3, String version) {
        when(s3.createMultipartUpload(any(Consumer.class)))
                .thenReturn(CreateMultipartUploadResponse.builder().uploadId("upload-id").build());
        when(s3.uploadPart(any(Consumer.class), any(RequestBody.class)))
                .thenReturn(UploadPartResponse.builder().eTag("etag").build());
        when(s3.completeMultipartUpload(any(Consumer.class)))
                .thenReturn(CompleteMultipartUploadResponse.builder().versionId(version).build());
        when(s3.abortMultipartUpload(any(Consumer.class)))
                .thenReturn(AbortMultipartUploadResponse.builder().build());
    }

    private static ResponseInputStream<GetObjectResponse> response(byte[] content) {
        return new ResponseInputStream<>(
                GetObjectResponse.builder().build(),
                AbortableInputStream.create(new ByteArrayInputStream(content)));
    }
}
