package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Hashes parts on single-threaded executors so each digest sees bytes in order. The caller owns
 * the digests and reads their results once every submitted update has finished.
 */
final class DigestPipeline {
    @FunctionalInterface
    interface DigestUpdate {
        void update(byte[] bytes, int offset, int length);
    }

    private final DigestUpdate md5;
    private final DigestUpdate sha256;
    private final AtomicLong nanos;
    private final ExecutorService md5Executor =
            Executors.newSingleThreadExecutor(namedThreads("s3-md5"));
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

    static ThreadFactory namedThreads(String prefix) {
        var counter = new AtomicLong();
        return task -> new Thread(task, prefix + "-" + counter.incrementAndGet());
    }
}
