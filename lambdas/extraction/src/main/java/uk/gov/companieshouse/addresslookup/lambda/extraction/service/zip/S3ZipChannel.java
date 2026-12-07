package uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;

final class S3ZipChannel implements SeekableByteChannel {
    private static final int BUFFER_BYTES = 8 * 1024 * 1024;

    private record Block(long start, int length, byte[] data) {
        @Override
        public boolean equals(Object other) {
            return other instanceof Block(long otherStart, int otherLength, byte[] otherData)
                    && start == otherStart
                    && length == otherLength
                    && Arrays.equals(data, otherData);
        }

        @Override
        public int hashCode() {
            return 31 * Objects.hash(start, length) + Arrays.hashCode(data);
        }

        @Override
        public String toString() {
            return "Block[start=" + start + ", length=" + length + ", bytes=" + data.length + "]";
        }
    }

    private final S3Client s3;
    private final String bucket;
    private final String key;
    private final String version;
    private final long size;
    private boolean open = true;
    private long position;
    private long readAheadEnd = -1;
    private long bufferStart = -1;
    private byte[] buffer = new byte[0];
    private int bufferLength;
    // While streaming a member, the next block downloads on a second thread while this one inflates.
    private byte[] spare;
    private Future<Block> prefetch;
    private ExecutorService prefetcher;

    S3ZipChannel(S3Client s3, String bucket, String key, String version) throws ZipException {
        this.s3 = s3;
        this.bucket = bucket;
        this.key = key;
        this.version = version;
        var head =
                s3.headObject(
                        HeadObjectRequest.builder().bucket(bucket).key(key).versionId(version).build());
        this.size = head.contentLength();
        if (!version.equals(head.versionId()))
            throw new IllegalStateException("Pinned FULL ZIP version changed: " + key);
        if (size <= 0)
            throw new ZipException("Empty FULL ZIP: " + key);
    }

    void readAheadThrough(long end) {
        if (end < 0 || end > size)
            throw new IllegalArgumentException("Invalid ZIP entry range");
        cancelPrefetch();
        readAheadEnd = end;
        bufferStart = -1;
        buffer = new byte[0];
        bufferLength = 0;
    }

    void stopReadAhead() {
        cancelPrefetch();
        readAheadEnd = -1;
        bufferStart = -1;
        buffer = new byte[0];
        bufferLength = 0;
        spare = null;
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
        ensureOpen();
        if (!dst.hasRemaining())
            return 0;
        if (position >= size)
            return -1;
        int total = 0;
        while (dst.hasRemaining() && position < size) {
            if (bufferStart < 0 || position < bufferStart || position >= bufferStart + bufferLength) {
                loadBlock(dst.remaining());
            }
            int offset = (int) (position - bufferStart);
            int count = Math.min(dst.remaining(), bufferLength - offset);
            dst.put(buffer, offset, count);
            position += count;
            total += count;
        }
        return total;
    }

    private void loadBlock(int wanted) throws IOException {
        int length =
                (int) Math.min(
                        size - position,
                        readAheadEnd < 0 ? wanted : Math.min(BUFFER_BYTES, readAheadEnd - position));
        if (length <= 0)
            throw new EOFException("ZIP member read exceeded compressed size");
        if (readAheadEnd < 0) {
            buffer = fetch(position, length, new byte[length]).data();
            bufferLength = length;
            bufferStart = position;
            return;
        }
        Block block = awaitPrefetch();
        if (block == null || block.start() != position) {
            block = fetch(position, length, spare != null ? spare : new byte[BUFFER_BYTES]);
        }
        spare = buffer.length == BUFFER_BYTES ? buffer : null;
        buffer = block.data();
        bufferLength = block.length();
        bufferStart = position;
        startPrefetch(position + block.length());
    }

    private void startPrefetch(long start) {
        long end = Math.min(size, readAheadEnd);
        if (start >= end)
            return;
        int length = (int) Math.min(BUFFER_BYTES, end - start);
        byte[] target = spare != null ? spare : new byte[BUFFER_BYTES];
        spare = null;
        if (prefetcher == null) {
            prefetcher =
                    Executors.newSingleThreadExecutor(
                            task -> {
                                var thread = new Thread(task, "s3-zip-prefetch");
                                thread.setDaemon(true);
                                return thread;
                            });
        }
        prefetch = prefetcher.submit(() -> fetch(start, length, target));
    }

    private Block awaitPrefetch() throws IOException {
        Future<Block> pending = prefetch;
        prefetch = null;
        if (pending == null)
            return null;
        try {
            return pending.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("ZIP read interrupted", interrupted);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof IOException io)
                throw io;
            if (failed.getCause() instanceof RuntimeException runtime)
                throw runtime;
            throw new IOException("ZIP prefetch failed", failed.getCause());
        }
    }

    private void cancelPrefetch() {
        if (prefetch != null) {
            prefetch.cancel(true);
            prefetch = null;
            // The cancelled download may still write to its array, so never reuse it.
            spare = null;
        }
    }

    private Block fetch(long start, int length, byte[] target) throws IOException {
        long end = start + length - 1;
        var request =
                GetObjectRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .versionId(version)
                        .range("bytes=" + start + "-" + end)
                        .build();
        try (var input = s3.getObject(request)) {
            String expectedRange = "bytes " + start + "-" + end + "/" + size;
            if (!expectedRange.equals(input.response().contentRange())
                    || !version.equals(input.response().versionId())) {
                throw new IOException("S3 did not return the pinned ZIP byte range");
            }
            if (input.readNBytes(target, 0, length) != length) {
                throw new EOFException("Truncated S3 ZIP byte range");
            }
        }
        return new Block(start, length, target);
    }

    @Override
    public int write(ByteBuffer src) {
        throw new NonWritableChannelException();
    }

    @Override
    public long position() throws IOException {
        ensureOpen();
        return position;
    }

    @Override
    public SeekableByteChannel position(long newPosition) throws IOException {
        ensureOpen();
        if (newPosition < 0)
            throw new IllegalArgumentException("Negative ZIP position");
        position = newPosition;
        return this;
    }

    @Override
    public long size() throws IOException {
        ensureOpen();
        return size;
    }

    @Override
    public SeekableByteChannel truncate(long newSize) {
        throw new NonWritableChannelException();
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public void close() {
        open = false;
        cancelPrefetch();
        if (prefetcher != null)
            prefetcher.shutdownNow();
        buffer = new byte[0];
        bufferLength = 0;
    }

    private void ensureOpen() throws ClosedChannelException {
        if (!open)
            throw new ClosedChannelException();
    }
}
