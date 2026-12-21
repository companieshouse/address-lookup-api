package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import java.io.IOException;
import java.io.InputStream;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/**
 * Overlaps reading, hashing and uploading: parts upload in parallel while the reader fills the next
 * buffer, and MD5 and SHA-256 run on their own threads. Parts complete in part order, and each
 * reports its timings to the {@link StreamingS3.ProgressListener}.
 */
final class PipelinedPartStreamer implements PartStreamer {
    private static final Logger LOG = LoggerFactory.getLogger(PipelinedPartStreamer.class.getName());

    private record UploadedPart(CompletedPart part, long uploadNanos) {}

    private record PendingPart(
            Future<UploadedPart> future,
            Future<?> md5Done,
            Future<?> sha256Done,
            PartBuffer buffer,
            int number,
            long bytes,
            long readNanos) {}

    private final MultipartS3 multipart;
    private final LongSupplier remaining;
    private final int bufferSize;
    private final int parallelUploads;
    private final StreamingS3.ProgressListener progress;

    PipelinedPartStreamer(
            MultipartS3 multipart,
            LongSupplier remaining,
            int bufferSize,
            int parallelUploads,
            StreamingS3.ProgressListener progress) {
        this.multipart = multipart;
        this.remaining = remaining;
        this.bufferSize = bufferSize;
        this.parallelUploads = parallelUploads;
        this.progress = progress;
    }

    // S3 requests may ignore cancellation; close() must not block the Lambda beyond the 5s cleanup.
    @SuppressWarnings({"java:S2093", "java:S2095"})
    @Override
    public StreamedParts stream(InputStream in, ObjectTarget target, String uploadId, long limit)
            throws IOException, NoSuchAlgorithmException {
        var executor = Executors.newFixedThreadPool(parallelUploads, DigestPipeline.namedThreads("s3-upload"));
        var digestNanos = new AtomicLong();
        var md5 = Digests.md5();
        var sha256 = Digests.sha256();
        var digests = new DigestPipeline(md5::update, sha256::update, digestNanos);
        int maxInFlight = parallelUploads * UploadSettings.IN_FLIGHT_PER_UPLOAD;
        var pending = new ArrayDeque<PendingPart>();
        // At most maxInFlight buffers exist; one is recycled only after its upload and digests end.
        var freeBuffers = new ArrayDeque<PartBuffer>();
        var parts = new ArrayList<CompletedPart>();
        long total = 0;
        var readNanos = new AtomicLong();
        long uploadNanos = 0;
        long startedAt = System.nanoTime();
        boolean finished = false;
        try {
            while (true) {
                if (pending.size() == maxInFlight) {
                    uploadNanos += collectPart(pending.peekFirst(), parts, uploadNanos, startedAt, digestNanos);
                    freeBuffers.add(pending.removeFirst().buffer());
                }
                check(remaining.getAsLong() > DEADLINE_MARGIN_MILLIS, StreamingS3.DeadlineApproachingException::new);

                var buffer = freeBuffers.isEmpty() ? new PartBuffer(bufferSize) : freeBuffers.poll();
                int length = fillBuffer(in, buffer, digests, readNanos);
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
                            var completed = multipart.uploadPart(target, uploadId, number, bytes, partLength);
                            return new UploadedPart(completed, System.nanoTime() - uploadStarted);
                        });
                pending.addLast(
                        new PendingPart(
                                part, digests.md5Done(), digests.sha256Done(), buffer, number, total, readNanos.get()));
            }
            while (!pending.isEmpty()) {
                uploadNanos += collectPart(pending.peekFirst(), parts, uploadNanos, startedAt, digestNanos);
                pending.removeFirst();
            }
            check(total > 0, "Empty object");
            finished = true;
            return new StreamedParts(
                    parts, total, HexFormat.of().formatHex(md5.digest()), HexFormat.of().formatHex(sha256.digest()));
        } finally {
            stopWorkers(finished, pending, executor, digests, target);
        }
    }

    private int fillBuffer(InputStream in, PartBuffer buffer, DigestPipeline digests, AtomicLong readNanos)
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

    private static void stopWorkers(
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

    private long collectPart(
            PendingPart pending, List<CompletedPart> parts, long uploadNanos, long startedAt, AtomicLong digestNanos)
            throws IOException {
        try {
            long waitMillis = remaining.getAsLong() - DEADLINE_MARGIN_MILLIS;
            check(waitMillis > 0, StreamingS3.DeadlineApproachingException::new);
            UploadedPart uploaded = awaitAll(waitMillis, pending.future(), pending.md5Done(), pending.sha256Done());
            parts.add(uploaded.part());
            long cumulativeUploadNanos = uploadNanos + uploaded.uploadNanos();
            progress.onPart(
                    new StreamingS3.PartProgress(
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
}
