package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/** Bounded multipart uploads, with checksum validation before completion. */
public final class StreamingS3 {
    private static final Logger LOG = LoggerFactory.getLogger(StreamingS3.class.getName());

    static final String BUCKET_FIELD = "bucket";
    static final String KEY_FIELD = "key";
    static final String SHA_256 = "SHA-256";
    private static final int DEFAULT_PART_SIZE_BYTES = 256 * 1024 * 1024;
    private static final int DEFAULT_PARALLEL_PART_SIZE_MB = 32;
    private static final int DEFAULT_PARALLEL_UPLOADS = 8;
    static final String PART_SIZE_ENV = "UPLOAD_PART_SIZE_MB";
    static final String PARALLELISM_ENV = "UPLOAD_PARALLELISM";
    private static final int MAX_PARTS = 10_000;
    // Parts are read in slices so hashing starts before the whole part is read, and buffers grow lazily.
    private static final int READ_SLICE_BYTES = 4 * 1024 * 1024;
    // Extra buffers let the reader keep reading while the oldest part's upload or digest finishes.
    private static final int IN_FLIGHT_PER_UPLOAD = 2;
    private static final long DEADLINE_MARGIN_MILLIS = 30_000;
    private static final String S3_VERSIONING_MESSAGE = "S3 versioning must be enabled";
    private static final String DEADLINE_MESSAGE =
            "Lambda deadline approaching; retry with a new object key";
    /** User metadata key sent as x-amz-meta-md5. S3 returns it without the prefix. */
    public static final String MD5_METADATA_KEY = "md5";

    public record Uploaded(String key, String version, String sha256, String md5, long bytes) {}

    public static final class ChecksumMismatchException extends Exception {
        public ChecksumMismatchException(String expected, String actual) {
            super("OS MD5 checksum mismatch: expected=" + expected + " actual=" + actual);
        }
    }

    public static final class SizeMismatchException extends IOException {
        public SizeMismatchException(long expectedSizeBytes, long actualSizeBytes) {
            super("SIZE_MISMATCH: expectedBytes=" + expectedSizeBytes + " actualBytes=" + actualSizeBytes);
        }
    }

    /** The Lambda is about to time out; a retry with a fresh invocation can succeed. */
    public static final class DeadlineApproachingException extends IOException {
        DeadlineApproachingException() {
            super(DEADLINE_MESSAGE);
        }
    }

    public static final class ExistingObjectVerificationException extends Exception {
        public ExistingObjectVerificationException(Throwable cause) {
            super("Could not verify existing extracted CSV", cause);
        }
    }

    @FunctionalInterface
    public interface BeforeCompletion {
        void run() throws IOException;
    }

    public record PartProgress(
            int partNumber,
            long bytes,
            long readNanos,
            long digestNanos,
            long uploadNanos,
            long elapsedNanos) {}

    @FunctionalInterface
    public interface ProgressListener {
        void onPart(PartProgress progress);
    }

    private final S3Client s3;
    private final LongSupplier remaining;
    private final int partSizeBytes;
    private final int parallelPartSizeBytes;
    private final int parallelUploads;
    private final ExistingObjectPolicy reuseExisting;

    public StreamingS3(S3Client s3, LongSupplier remaining) {
        this(
                s3,
                remaining,
                new ReleaseStore(s3),
                DEFAULT_PART_SIZE_BYTES,
                boundedEnv(PART_SIZE_ENV, DEFAULT_PARALLEL_PART_SIZE_MB, 8, 256) * 1024 * 1024,
                boundedEnv(PARALLELISM_ENV, DEFAULT_PARALLEL_UPLOADS, 1, 16));
        checkBufferBudget(parallelPartSizeBytes, parallelUploads, Runtime.getRuntime().maxMemory());
    }

    static void checkBufferBudget(long partSizeBytes, int uploads, long maxHeapBytes) {
        long pooled = partSizeBytes * uploads * IN_FLIGHT_PER_UPLOAD;
        check(
                pooled <= maxHeapBytes / 2,
                PART_SIZE_ENV + " x " + PARALLELISM_ENV + " needs " + (pooled >> 20)
                        + " MB of buffers, over half of the " + (maxHeapBytes >> 20) + " MB heap");
    }

    StreamingS3(S3Client s3, LongSupplier remaining, ReleaseStore releaseStore, int partSizeBytes) {
        this(
                s3,
                remaining,
                releaseStore,
                partSizeBytes,
                DEFAULT_PARALLEL_PART_SIZE_MB * 1024 * 1024,
                DEFAULT_PARALLEL_UPLOADS);
    }

    private StreamingS3(
            S3Client s3,
            LongSupplier remaining,
            ReleaseStore releaseStore,
            int partSizeBytes,
            int parallelPartSizeBytes,
            int parallelUploads) {
        this.s3 = s3;
        this.remaining = remaining;
        this.partSizeBytes = partSizeBytes;
        this.parallelPartSizeBytes = parallelPartSizeBytes;
        this.parallelUploads = parallelUploads;
        this.reuseExisting = ExistingObjectPolicy.reuseIfIdentical(s3, releaseStore);
    }

    private static int boundedEnv(String name, int fallback, int min, int max) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank())
            return fallback;
        int value;
        try {
            value = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be an integer", e);
        }
        check(value >= min && value <= max, name + " must be between " + min + " and " + max);
        return value;
    }

    public Uploaded put(InputStream in, String bucket, String key, String expectedMd5, long limit)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        var verifier =
                expectedMd5 == null ? ChecksumVerifier.none() : ChecksumVerifier.md5(expectedMd5);
        return put(
                in,
                new ObjectTarget(bucket, key),
                limit,
                verifier,
                ExistingObjectPolicy.failOnConflict(),
                null,
                null);
    }

    public Uploaded putIdempotent(InputStream in, String bucket, String key, long limit)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        return put(
                in,
                new ObjectTarget(bucket, key),
                limit,
                ChecksumVerifier.none(),
                reuseExisting,
                null,
                null);
    }

    public Uploaded putIdempotentWithProgress(
            InputStream in, String bucket, String key, long limit, ProgressListener progress)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        return put(
                in,
                new ObjectTarget(bucket, key),
                limit,
                ChecksumVerifier.none(),
                reuseExisting,
                null,
                progress);
    }

    public record Recovery(String previousVersion, String sha256, long bytes, boolean allowExisting) {}

    public Uploaded putRecoverMissingWithProgress(
            InputStream in,
            String bucket,
            String key,
            long limit,
            Recovery recovery,
            ProgressListener progress)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        var target = new ObjectTarget(bucket, key);
        return put(
                in,
                target,
                limit,
                new RecoverMissing(
                        s3,
                        new ReleaseStore(s3),
                        recovery.previousVersion(),
                        recovery.sha256(),
                        recovery.bytes(),
                        recovery.allowExisting()),
                null,
                progress,
                new UploadOptions(
                        ChecksumVerifier.none(), new RecoveryExpectation(recovery.sha256(), recovery.bytes())));
    }

    public Uploaded putIdempotent(
            InputStream in, String bucket, String key, long limit, BeforeCompletion beforeCompletion)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        return put(
                in,
                new ObjectTarget(bucket, key),
                limit,
                ChecksumVerifier.none(),
                reuseExisting,
                beforeCompletion,
                null);
    }

    public Uploaded putOverwrite(InputStream in, String bucket, String key, long limit)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        return putOverwrite(in, bucket, key, null, limit);
    }

    public Uploaded putOverwrite(
            InputStream in, String bucket, String key, String expectedMd5, long limit)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        return putOverwrite(in, bucket, key, expectedMd5, limit, null);
    }

    /**
     * As {@link #putOverwrite(InputStream, String, String, String, long)}, with object tags (URL
     * query form, for example {@code retention=download}) set when the upload is created.
     */
    public Uploaded putOverwrite(
            InputStream in, String bucket, String key, String expectedMd5, long limit, String tagging)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        return putOverwrite(in, bucket, key, expectedMd5, null, limit, tagging);
    }

    /**
     * As above, and the streamed size must equal {@code expectedSizeBytes}. Null skips the size check.
     * A non-null {@code expectedMd5} is also set as x-amz-meta-md5 when the upload is created. S3
     * accepts user metadata only at that point. The upload completes only if the MD5 matches.
     */
    public Uploaded putOverwrite(
            InputStream in,
            String bucket,
            String key,
            String expectedMd5,
            Long expectedSizeBytes,
            long limit,
            String tagging)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        check(expectedSizeBytes == null || expectedSizeBytes > 0, "Invalid expected ZIP size");
        return put(
                in,
                new ObjectTarget(bucket, key),
                limit,
                ExistingObjectPolicy.overwrite(),
                null,
                null,
                new UploadOptions(
                        expectedMd5 == null ? ChecksumVerifier.none() : ChecksumVerifier.md5(expectedMd5),
                        null,
                        tagging,
                        expectedSizeBytes,
                        expectedMd5 == null ? null : Map.of(MD5_METADATA_KEY, expectedMd5)));
    }

    public static String checksumKey(String key) {
        return KeyLayout.checksumKey(key);
    }

    private Uploaded put(
            InputStream in,
            ObjectTarget target,
            long limit,
            ChecksumVerifier verifier,
            ExistingObjectPolicy policy,
            BeforeCompletion beforeCompletion,
            ProgressListener progress)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        return put(
                in, target, limit, policy, beforeCompletion, progress, new UploadOptions(verifier, null));
    }

    private record RecoveryExpectation(String sha256, long bytes) {}

    private record UploadOptions(
            ChecksumVerifier supplier,
            RecoveryExpectation recovery,
            String tagging,
            Long expectedSizeBytes,
            Map<String, String> metadata) {
        UploadOptions(ChecksumVerifier supplier, RecoveryExpectation recovery) {
            this(supplier, recovery, null, null, null);
        }
    }

    private Uploaded put(
            InputStream in,
            ObjectTarget target,
            long limit,
            ExistingObjectPolicy policy,
            BeforeCompletion beforeCompletion,
            ProgressListener progress,
            UploadOptions options)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        String uploadId =
                s3.createMultipartUpload(
                        b -> b.bucket(target.bucket())
                                .key(target.key())
                                .tagging(options.tagging())
                                .metadata(options.metadata()))
                        .uploadId();
        LOG.info("Multipart upload started", target.logFields());

        try {
            var streamed = uploadParts(in, target, uploadId, limit, progress);

            if (options.recovery() != null) {
                check(
                        options.recovery().bytes() == streamed.bytes()
                                && options.recovery().sha256().equals(streamed.sha256()),
                        "Recovered ZIP member differs from recorded checksum: " + target.key());
            }
            if (options.expectedSizeBytes() != null && streamed.bytes() != options.expectedSizeBytes()) {
                throw new SizeMismatchException(options.expectedSizeBytes(), streamed.bytes());
            }
            // Complete the multipart upload only after proving the supplier checksum matches.
            options.supplier().verify(streamed.md5());
            if (beforeCompletion != null) {
                beforeCompletion.run();
            }
            long completeStarted = System.nanoTime();
            String version = completeUpload(target, uploadId, streamed, policy);
            LOG.info(
                    "Multipart upload assembled",
                    Map.of(
                            BUCKET_FIELD,
                            target.bucket(),
                            KEY_FIELD,
                            target.key(),
                            "complete_ms",
                            (System.nanoTime() - completeStarted) / 1_000_000));

            var uploaded =
                    new Uploaded(target.key(), version, streamed.sha256(), streamed.md5(), streamed.bytes());
            long evidenceStarted = System.nanoTime();
            saveChecksumEvidence(target, uploaded, policy);
            LOG.info(
                    "Checksum evidence saved",
                    Map.of(
                            BUCKET_FIELD,
                            target.bucket(),
                            KEY_FIELD,
                            target.key(),
                            "evidence_ms",
                            (System.nanoTime() - evidenceStarted) / 1_000_000));
            return uploaded;
        } catch (Exception e) {
            abortIncompleteUpload(target, uploadId, e);
            throw e;
        }
    }

    /**
     * Streams the input into bounded parts, hashing as it goes; never re-reads the object from S3.
     */
    private StreamedParts uploadParts(
            InputStream in, ObjectTarget target, String uploadId, long limit, ProgressListener progress)
            throws IOException, NoSuchAlgorithmException {
        if (progress != null) {
            return uploadPartsConcurrent(in, target, uploadId, limit, progress);
        }
        var parts = new ArrayList<CompletedPart>();
        var md5 = md5ForIntegrity();
        var sha256 = MessageDigest.getInstance(SHA_256);
        long total = 0;
        // Uploads are synchronous here, so one buffer is reused for every part.
        var buffer = new PartBuffer(partSizeBytes);

        while (true) {
            check(remaining.getAsLong() > DEADLINE_MARGIN_MILLIS, DeadlineApproachingException::new);

            int length = 0;
            int slice;
            while (length < partSizeBytes
                    && (slice = buffer.fillSlice(in, length, partSizeBytes)) > 0) {
                length += slice;
            }
            if (length == 0) {
                break;
            }
            total += length;
            check(
                    total <= limit && parts.size() < MAX_PARTS, "Object exceeds configured streaming budget");

            md5.update(buffer.data(), 0, length);
            sha256.update(buffer.data(), 0, length);
            parts.add(uploadPart(target, uploadId, parts.size() + 1, buffer.data(), length));
        }

        check(total > 0, "Empty object");
        return new StreamedParts(
                parts,
                total,
                HexFormat.of().formatHex(md5.digest()),
                HexFormat.of().formatHex(sha256.digest()));
    }

    /** A reusable part buffer that grows on demand up to its cap, so small objects stay small. */
    private static final class PartBuffer {
        private final int cap;
        private byte[] data = new byte[0];

        PartBuffer(int cap) {
            this.cap = cap;
        }

        byte[] data() {
            return data;
        }

        /** Reads up to one slice at {@code from}; returns 0 only at end of stream or when full. */
        int fillSlice(InputStream in, int from, int max) throws IOException {
            int want = Math.min(READ_SLICE_BYTES, Math.min(max, cap) - from);
            if (want <= 0)
                return 0;
            if (data.length < from + want) {
                data = Arrays.copyOf(data, Math.clamp(data.length * 2L, from + want, cap));
            }
            int read = 0;
            while (read < want) {
                int n = in.read(data, from + read, want - read);
                if (n < 0)
                    break;
                read += n;
            }
            return read;
        }
    }

    private record UploadedPart(CompletedPart part, long uploadNanos) {}

    private record PendingPart(
            Future<UploadedPart> future,
            Future<?> md5Done,
            Future<?> sha256Done,
            PartBuffer buffer,
            int number,
            long bytes,
            long readNanos) {}

    // S3 requests may ignore cancellation; close() must not block the Lambda beyond the 5s cleanup.
    @SuppressWarnings({"java:S2093", "java:S2095"})
    private StreamedParts uploadPartsConcurrent(
            InputStream in, ObjectTarget target, String uploadId, long limit, ProgressListener progress)
            throws IOException, NoSuchAlgorithmException {
        var executor = Executors.newFixedThreadPool(parallelUploads, namedThreads("s3-upload"));
        var digestNanos = new AtomicLong();
        var md5 = md5ForIntegrity();
        var sha256 = MessageDigest.getInstance(SHA_256);
        var digests = new DigestPipeline(md5::update, sha256::update, digestNanos);
        int maxInFlight = parallelUploads * IN_FLIGHT_PER_UPLOAD;
        var pending = new ArrayDeque<PendingPart>();
        // At most maxInFlight buffers exist; one is recycled only after its upload and digests end.
        var freeBuffers = new ArrayDeque<PartBuffer>();
        int bufferSize = Math.min(partSizeBytes, parallelPartSizeBytes);
        var parts = new ArrayList<CompletedPart>();
        long total = 0;
        var readNanos = new AtomicLong();
        long uploadNanos = 0;
        long startedAt = System.nanoTime();
        boolean finished = false;
        try {
            while (true) {
                if (pending.size() == maxInFlight) {
                    uploadNanos +=
                            collectPart(pending.peekFirst(), parts, progress, uploadNanos, startedAt, digestNanos);
                    freeBuffers.add(pending.removeFirst().buffer());
                }
                check(remaining.getAsLong() > DEADLINE_MARGIN_MILLIS, DeadlineApproachingException::new);

                var buffer = freeBuffers.isEmpty() ? new PartBuffer(bufferSize) : freeBuffers.poll();
                int length = fillBuffer(in, buffer, bufferSize, digests, readNanos);
                if (length == 0)
                    break;
                total += length;
                check(
                        total <= limit && parts.size() + pending.size() < MAX_PARTS,
                        "Object exceeds configured streaming budget");

                byte[] bytes = buffer.data();
                final int partLength = length;
                int number = parts.size() + pending.size() + 1;
                var part =
                        executor.submit(() -> {
                            long uploadStarted = System.nanoTime();
                            var completed = uploadPart(target, uploadId, number, bytes, partLength);
                            return new UploadedPart(completed, System.nanoTime() - uploadStarted);
                        });
                pending.addLast(
                        new PendingPart(
                                part, digests.md5Done(), digests.sha256Done(), buffer, number, total, readNanos.get()));
            }
            while (!pending.isEmpty()) {
                uploadNanos +=
                        collectPart(pending.peekFirst(), parts, progress, uploadNanos, startedAt, digestNanos);
                pending.removeFirst();
            }
            check(total > 0, "Empty object");
            finished = true;
            return new StreamedParts(
                    parts,
                    total,
                    HexFormat.of().formatHex(md5.digest()),
                    HexFormat.of().formatHex(sha256.digest()));
        } finally {
            stopWorkers(finished, pending, executor, digests, target);
        }
    }

    private static int fillBuffer(
            InputStream in, PartBuffer buffer, int bufferSize, DigestPipeline digests, AtomicLong readNanos)
            throws IOException {
        int length = 0;
        while (length < bufferSize) {
            long started = System.nanoTime();
            int slice = buffer.fillSlice(in, length, bufferSize);
            readNanos.addAndGet(System.nanoTime() - started);
            if (slice == 0)
                break;
            digests.submit(buffer.data(), length, slice);
            length += slice;
        }
        return length;
    }

    private void stopWorkers(
            boolean finished,
            Deque<PendingPart> pending,
            ExecutorService executor,
            DigestPipeline digests,
            ObjectTarget target) {
        if (finished) {
            executor.shutdown();
            digests.shutdown();
            executor.close();
            return;
        }
        pending.forEach(part -> part.future().cancel(true));
        executor.shutdownNow();
        digests.shutdownNow();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.error("Multipart upload workers did not stop after cancellation", target.logFields());
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        if (executor.isTerminated())
            executor.close();
    }

    @FunctionalInterface
    private interface DigestUpdate {
        void update(byte[] bytes, int offset, int length);
    }

    /**
     * Hashes parts on single-threaded executors so each digest sees bytes in order. The caller owns
     * the digests and reads their results once every submitted update has finished.
     */
    private static final class DigestPipeline {
        private final DigestUpdate md5;
        private final DigestUpdate sha256;
        private final AtomicLong nanos;
        private final ExecutorService md5Executor = Executors.newSingleThreadExecutor(namedThreads("s3-md5"));
        private final ExecutorService sha256Executor =
                Executors.newSingleThreadExecutor(namedThreads("s3-sha256"));
        private Future<Void> md5Done;
        private Future<Void> sha256Done;

        DigestPipeline(DigestUpdate md5, DigestUpdate sha256, AtomicLong nanos) {
            this.md5 = md5;
            this.sha256 = sha256;
            this.nanos = nanos;
        }

        void submit(byte[] data, int offset, int length) {
            md5Done = md5Executor.submit(() -> timedUpdate(md5, data, offset, length));
            sha256Done = sha256Executor.submit(() -> timedUpdate(sha256, data, offset, length));
        }

        private Void timedUpdate(DigestUpdate digest, byte[] bytes, int offset, int length) {
            long started = System.nanoTime();
            digest.update(bytes, offset, length);
            nanos.addAndGet(System.nanoTime() - started);
            return null;
        }

        Future<Void> md5Done() {
            return md5Done;
        }

        Future<Void> sha256Done() {
            return sha256Done;
        }

        void shutdown() {
            md5Executor.shutdown();
            sha256Executor.shutdown();
        }

        void shutdownNow() {
            md5Executor.shutdownNow();
            sha256Executor.shutdownNow();
        }
    }

    private static ThreadFactory namedThreads(String prefix) {
        var counter = new AtomicLong();
        return task -> new Thread(task, prefix + "-" + counter.incrementAndGet());
    }

    private long collectPart(
            PendingPart pending,
            List<CompletedPart> parts,
            ProgressListener progress,
            long uploadNanos,
            long startedAt,
            AtomicLong digestNanos)
            throws IOException {
        try {
            long waitMillis = remaining.getAsLong() - DEADLINE_MARGIN_MILLIS;
            check(waitMillis > 0, DeadlineApproachingException::new);
            UploadedPart uploaded =
                    awaitAll(waitMillis, pending.future(), pending.md5Done(), pending.sha256Done());
            parts.add(uploaded.part());
            long cumulativeUploadNanos = uploadNanos + uploaded.uploadNanos();
            progress.onPart(
                    new PartProgress(
                            pending.number(),
                            pending.bytes(),
                            pending.readNanos(),
                            digestNanos.get(),
                            cumulativeUploadNanos,
                            System.nanoTime() - startedAt));
            return uploaded.uploadNanos();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Multipart upload interrupted", interrupted);
        } catch (TimeoutException timeout) {
            throw new IOException("Multipart upload deadline approaching", timeout);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof RuntimeException runtime)
                throw runtime;
            if (failed.getCause() instanceof Error error)
                throw error;
            throw new IOException("Multipart upload part failed", failed.getCause());
        }
    }

    /** Waits for every future within one shared budget and returns the first future's result. */
    static <T> T awaitAll(long budgetMillis, Future<T> first, Future<?>... rest)
            throws InterruptedException, ExecutionException, TimeoutException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis);
        T result = first.get(budgetMillis, TimeUnit.MILLISECONDS);
        for (Future<?> future : rest) {
            future.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        }
        return result;
    }

    private CompletedPart uploadPart(
            ObjectTarget target, String uploadId, int partNumber, byte[] bytes, int length) {
        var response =
                s3.uploadPart(
                        b -> b.bucket(target.bucket())
                                .key(target.key())
                                .uploadId(uploadId)
                                .partNumber(partNumber)
                                .contentLength((long) length),
                        // An upload may retry the body; reuse the immutable part without copying it.
                        RequestBody.fromContentProvider(
                                () -> new ByteArrayInputStream(bytes, 0, length),
                                length,
                                "application/octet-stream"));
        return CompletedPart.builder().partNumber(partNumber).eTag(response.eTag()).build();
    }

    private String completeUpload(
            ObjectTarget target, String uploadId, StreamedParts streamed, ExistingObjectPolicy policy)
            throws ExistingObjectVerificationException {
        try {
            var result =
                    policy.overwritesExisting()
                            ? s3.completeMultipartUpload(b -> b.bucket(target.bucket())
                                    .key(target.key())
                                    .uploadId(uploadId)
                                    .multipartUpload(m -> m.parts(streamed.parts())))
                            : s3.completeMultipartUpload(b -> b.bucket(target.bucket())
                                    .key(target.key())
                                    .uploadId(uploadId)
                                    .ifNoneMatch("*")
                                    .multipartUpload(m -> m.parts(streamed.parts())));
            return requireVersioned(result.versionId());
        } catch (S3Exception e) {
            if (!ReleaseStore.isPreconditionFailed(e)) {
                throw e;
            }
            return policy.resolveObjectConflict(target, uploadId, streamed.sha256(), e);
        }
    }

    /** Stores checksum evidence separately from the uploaded object. */
    private void saveChecksumEvidence(
            ObjectTarget target, Uploaded uploaded, ExistingObjectPolicy policy) throws IOException {
        String checksumKey = checksumKey(target.key());
        String evidence = JSON.writeValueAsString(evidenceOf(target, uploaded));
        try {
            if (policy.overwritesExisting()) {
                s3.putObject(
                        b -> b.bucket(target.bucket()).key(checksumKey), RequestBody.fromString(evidence));
            } else {
                s3.putObject(
                        b -> b.bucket(target.bucket()).key(checksumKey).ifNoneMatch("*"),
                        RequestBody.fromString(evidence));
            }
            LOG.info(
                    "Multipart upload completed",
                    Map.of(
                            BUCKET_FIELD,
                            target.bucket(),
                            KEY_FIELD,
                            uploaded.key(),
                            "bytes",
                            uploaded.bytes(),
                            "version",
                            uploaded.version()));
        } catch (S3Exception e) {
            if (!ReleaseStore.isPreconditionFailed(e)) {
                throw e;
            }
            policy.resolveEvidenceConflict(target, checksumKey, evidence, e);
        }
    }

    private static Map<String, Object> evidenceOf(ObjectTarget target, Uploaded uploaded) {
        return Map.of(
                BUCKET_FIELD,
                target.bucket(),
                KEY_FIELD,
                target.key(),
                "versionId",
                uploaded.version(),
                "md5",
                uploaded.md5(),
                "sha256",
                uploaded.sha256(),
                "bytes",
                uploaded.bytes());
    }

    static String requireVersioned(String version) {
        check(version != null && !"null".equals(version), S3_VERSIONING_MESSAGE);
        return version;
    }

    // Best effort cleanup: incomplete multipart uploads should not become readable objects.
    private void abortIncompleteUpload(ObjectTarget target, String uploadId, Exception failure) {
        LOG.error("Multipart upload failed", failure, target.logFields());
        try {
            s3.abortMultipartUpload(b -> b.bucket(target.bucket()).key(target.key()).uploadId(uploadId));
            LOG.info("Incomplete multipart upload cleaned up", target.logFields());
        } catch (Exception abortFailure) {
            LOG.error("Incomplete multipart upload cleanup failed", abortFailure, target.logFields());
        }
    }

    private record StreamedParts(List<CompletedPart> parts, long bytes, String md5, String sha256) {}

    private static MessageDigest md5ForIntegrity() throws NoSuchAlgorithmException {
        // MD5 verifies the supplier checksum; it is not used for security.
        return MessageDigest.getInstance("MD5"); // NOSONAR java:S4790
    }
}
