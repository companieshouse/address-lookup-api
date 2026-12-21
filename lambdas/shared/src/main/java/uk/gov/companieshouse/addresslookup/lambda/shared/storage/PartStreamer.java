package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import java.io.IOException;
import java.io.InputStream;
import java.security.NoSuchAlgorithmException;

/**
 * Strategy that streams an input into the parts of one multipart upload, hashing as it goes. It
 * never re-reads the object from S3. Each implementation stops with
 * {@link StreamingS3.DeadlineApproachingException} when the Lambda is near its deadline, and
 * rejects an empty object or one over the byte limit or the part limit.
 */
interface PartStreamer {
    long DEADLINE_MARGIN_MILLIS = 30_000;
    int MAX_PARTS = 10_000;

    StreamedParts stream(InputStream in, ObjectTarget target, String uploadId, long limit)
            throws IOException, NoSuchAlgorithmException;
}
