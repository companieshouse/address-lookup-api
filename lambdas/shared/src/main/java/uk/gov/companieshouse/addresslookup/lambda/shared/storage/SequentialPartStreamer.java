package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import java.io.IOException;
import java.io.InputStream;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.function.LongSupplier;
import software.amazon.awssdk.services.s3.model.CompletedPart;

/**
 * Reads a part, hashes it, uploads it, then reads the next. One buffer serves every part. Best for
 * small objects, where a pipeline's threads and buffers cost more than they save.
 */
final class SequentialPartStreamer implements PartStreamer {
    private final MultipartS3 multipart;
    private final LongSupplier remaining;
    private final int partSizeBytes;

    SequentialPartStreamer(MultipartS3 multipart, LongSupplier remaining, int partSizeBytes) {
        this.multipart = multipart;
        this.remaining = remaining;
        this.partSizeBytes = partSizeBytes;
    }

    @Override
    public StreamedParts stream(InputStream in, ObjectTarget target, String uploadId, long limit)
            throws IOException, NoSuchAlgorithmException {
        var parts = new ArrayList<CompletedPart>();
        var md5 = Digests.md5();
        var sha256 = Digests.sha256();
        long total = 0;
        // Uploads are synchronous here, so one buffer is reused for every part.
        var buffer = new PartBuffer(partSizeBytes);

        while (true) {
            check(remaining.getAsLong() > DEADLINE_MARGIN_MILLIS, StreamingS3.DeadlineApproachingException::new);

            int length = 0;
            int slice;
            while (length < partSizeBytes && (slice = buffer.fillSlice(in, length, partSizeBytes)) > 0) {
                length += slice;
            }
            if (length == 0) {
                break;
            }
            total += length;
            check(total <= limit && parts.size() < MAX_PARTS, "Object exceeds configured streaming budget");

            md5.update(buffer.data(), 0, length);
            sha256.update(buffer.data(), 0, length);
            parts.add(multipart.uploadPart(target, uploadId, parts.size() + 1, buffer.data(), length));
        }

        check(total > 0, "Empty object");
        return new StreamedParts(
                parts, total, HexFormat.of().formatHex(md5.digest()), HexFormat.of().formatHex(sha256.digest()));
    }
}
