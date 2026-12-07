package uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.NonWritableChannelException;
import java.util.Arrays;
import java.util.Random;
import java.util.zip.ZipException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.shared.testsupport.FakeS3;

final class S3ZipChannelTest {
    private static final String KEY = "landing/data.zip";
    private static final int BLOCK = 8 * 1024 * 1024;

    private FakeS3 fake;
    private S3Client s3;
    private byte[] content;

    @BeforeEach
    void setUp() {
        fake = new FakeS3();
        s3 = spy(fake.client());
        content = new byte[BLOCK * 2 + 12_345];
        new Random(42).nextBytes(content);
        fake.objects.put(KEY, content);
        fake.versions.put(KEY, "v1");
    }

    private S3ZipChannel channel() throws ZipException {
        return new S3ZipChannel(s3, "bucket", KEY, "v1");
    }

    private static byte[] readAll(S3ZipChannel channel, int length) throws IOException {
        var out = ByteBuffer.allocate(length);
        while (out.hasRemaining() && channel.read(out) >= 0) {
            // keep reading until the buffer is full or the channel ends
        }
        return out.array();
    }

    @Test
    void rejectsVersionChangedAfterPinning() {
        fake.versions.put(KEY, "v2");

        assertThrows(IllegalStateException.class, this::channel);
    }

    @Test
    void rejectsEmptyArchive() {
        fake.objects.put(KEY, new byte[0]);

        assertThrows(ZipException.class, this::channel);
    }

    @Test
    void readsDirectlyWithoutReadAhead() throws Exception {
        try (var channel = channel()) {
            channel.position(100);
            var out = ByteBuffer.allocate(50);

            assertEquals(50, channel.read(out));
            assertArrayEquals(Arrays.copyOfRange(content, 100, 150), out.array());
            assertEquals(150, channel.position());
            assertEquals(content.length, channel.size());
            assertEquals(0, channel.read(ByteBuffer.allocate(0)));
            channel.position(content.length);
            assertEquals(-1, channel.read(ByteBuffer.allocate(1)));
        }
    }

    @Test
    void streamsAcrossBlocksWithPrefetch() throws Exception {
        try (var channel = channel()) {
            channel.readAheadThrough(content.length);

            assertArrayEquals(content, readAll(channel, content.length));
            channel.stopReadAhead();
        }
    }

    @Test
    void refetchesWhenSeekMissesPrefetchedBlock() throws Exception {
        try (var channel = channel()) {
            channel.readAheadThrough(content.length);
            readAll(channel, 10);
            channel.position(BLOCK + 5L);

            var out = ByteBuffer.allocate(20);
            channel.read(out);

            assertArrayEquals(Arrays.copyOfRange(content, BLOCK + 5, BLOCK + 25), out.array());
        }
    }

    @Test
    void restartingReadAheadDiscardsPendingPrefetch() throws Exception {
        try (var channel = channel()) {
            channel.readAheadThrough(content.length);
            readAll(channel, 10);
            channel.readAheadThrough(BLOCK);
            channel.position(0);

            assertArrayEquals(Arrays.copyOf(content, 64), readAll(channel, 64));
        }
    }

    @Test
    void reportsReadBeyondReadAheadRange() throws Exception {
        try (var channel = channel()) {
            channel.readAheadThrough(10);
            channel.position(10);

            assertThrows(EOFException.class, () -> channel.read(ByteBuffer.allocate(1)));
        }
    }

    @Test
    void rejectsInvalidReadAheadRange() throws Exception {
        try (var channel = channel()) {
            assertThrows(IllegalArgumentException.class, () -> channel.readAheadThrough(-1));
            assertThrows(
                    IllegalArgumentException.class, () -> channel.readAheadThrough(content.length + 1L));
            assertThrows(IllegalArgumentException.class, () -> channel.position(-1));
        }
    }

    @Test
    void propagatesPrefetchRuntimeFailure() throws Exception {
        try (var channel = channel()) {
            doAnswer(
                    invocation -> {
                        GetObjectRequest request = invocation.getArgument(0);
                        if (request.range().startsWith("bytes=0-"))
                            return fake.client().getObject(request);
                        throw S3Exception.builder().statusCode(500).message("boom").build();
                    })
                    .when(s3)
                    .getObject(any(GetObjectRequest.class));
            channel.readAheadThrough(content.length);

            assertThrows(S3Exception.class, () -> readAll(channel, content.length));
        }
    }

    @Test
    void rejectsRangeThatS3DoesNotHonour() throws Exception {
        try (var channel = channel()) {
            stubBody("bytes 0-0/1", "v1", new byte[1]);

            assertThrows(IOException.class, () -> channel.read(ByteBuffer.allocate(10)));
        }
    }

    @Test
    void rejectsDifferentVersionInRangeResponse() throws Exception {
        try (var channel = channel()) {
            stubBody("bytes 0-9/" + content.length, "other", new byte[10]);

            assertThrows(IOException.class, () -> channel.read(ByteBuffer.allocate(10)));
        }
    }

    @Test
    void rejectsTruncatedRangeBody() throws Exception {
        try (var channel = channel()) {
            stubBody("bytes 0-9/" + content.length, "v1", new byte[3]);

            assertThrows(EOFException.class, () -> channel.read(ByteBuffer.allocate(10)));
        }
    }

    @Test
    void isReadOnlyAndRejectsUseAfterClose() throws Exception {
        var channel = channel();
        assertTrue(channel.isOpen());
        var oneByte = ByteBuffer.allocate(1);
        assertThrows(NonWritableChannelException.class, () -> channel.write(oneByte));
        assertThrows(NonWritableChannelException.class, () -> channel.truncate(0));

        channel.readAheadThrough(content.length);
        readAll(channel, 10);
        channel.close();

        assertFalse(channel.isOpen());
        assertThrows(ClosedChannelException.class, () -> channel.read(oneByte));
        assertThrows(ClosedChannelException.class, channel::position);
        assertThrows(ClosedChannelException.class, channel::size);
        assertThrows(ClosedChannelException.class, () -> channel.position(0));
    }

    private void stubBody(String contentRange, String version, byte[] body) {
        var response = GetObjectResponse.builder().contentRange(contentRange).versionId(version).build();
        doReturn(
                new ResponseInputStream<>(
                        response, AbortableInputStream.create(new ByteArrayInputStream(body))))
                .when(s3)
                .getObject(any(GetObjectRequest.class));
    }
}
