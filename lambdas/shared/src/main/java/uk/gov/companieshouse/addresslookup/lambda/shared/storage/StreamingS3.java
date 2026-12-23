package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import java.io.IOException;
import java.io.InputStream;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.function.LongSupplier;
import software.amazon.awssdk.services.s3.S3Client;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.MultipartUploader.RecoveryExpectation;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.MultipartUploader.UploadOptions;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;

/**
 * Bounded multipart uploads, with checksum validation before completion. A facade: each entry
 * point picks the existing-object policy, the checks and the part streamer, and
 * {@link MultipartUploader} runs the upload.
 */
public final class StreamingS3 {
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

    public record Recovery(String previousVersion, String sha256, long bytes, boolean allowExisting) {}

    /** Inputs specific to an overwrite upload; every member is optional. */
    public record OverwriteOptions(String expectedMd5, Long expectedSizeBytes, String tagging) {}

    private final S3Client s3;
    private final LongSupplier remaining;
    private final UploadSettings settings;
    private final MultipartS3 multipart;
    private final MultipartUploader uploader;
    private final ExistingObjectPolicy reuseExisting;

    public StreamingS3(S3Client s3, LongSupplier remaining) {
        this(s3, remaining, new ReleaseStore(s3), UploadSettings.fromEnvironment());
    }

    StreamingS3(S3Client s3, LongSupplier remaining, ReleaseStore releaseStore, int partSizeBytes) {
        this(s3, remaining, releaseStore, UploadSettings.withPartSize(partSizeBytes));
    }

    private StreamingS3(S3Client s3, LongSupplier remaining, ReleaseStore releaseStore, UploadSettings settings) {
        this.s3 = s3;
        this.remaining = remaining;
        this.settings = settings;
        this.multipart = new MultipartS3(s3);
        this.uploader = new MultipartUploader(multipart, new ChecksumEvidence(s3));
        this.reuseExisting = ExistingObjectPolicy.reuseIfIdentical(s3, releaseStore);
    }

    /** Uploads sequentially; an existing object is reused only if identical. */
    public Uploaded putIdempotent(InputStream in, String bucket, String key, long limit)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        return putIdempotentWithProgress(in, bucket, key, limit, null);
    }

    /** As {@link #putIdempotent}; a non-null {@code progress} selects the pipelined path. */
    public Uploaded putIdempotentWithProgress(
            InputStream in, String bucket, String key, long limit, ProgressListener progress)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        return upload(
                in, bucket, key, limit, progress, reuseExisting, new UploadOptions(ChecksumVerifier.none(), null));
    }

    /**
     * Re-uploads an object whose recorded version is missing. The streamed bytes must match the
     * recorded SHA-256 and size before the upload completes.
     */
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
        var policy =
                new RecoverMissing(
                        s3,
                        new ReleaseStore(s3),
                        recovery.previousVersion(),
                        recovery.sha256(),
                        recovery.bytes(),
                        recovery.allowExisting());
        return upload(
                in,
                bucket,
                key,
                limit,
                progress,
                policy,
                new UploadOptions(
                        ChecksumVerifier.none(), new RecoveryExpectation(recovery.sha256(), recovery.bytes())));
    }

    /**
     * Uploads at the same key, overwriting any existing object, with object tags (URL query form,
     * for example {@code retention=download}) set when the upload is created. A non-null
     * {@code expectedSizeBytes} must equal the streamed size. A non-null {@code expectedMd5} is set
     * as x-amz-meta-md5 when the upload is created (S3 accepts user metadata only then), and the
     * upload completes only if the MD5 matches. A non-null {@code progress} selects the pipelined
     * path: reading, hashing and part uploads overlap, with parts uploaded in parallel.
     */
    public Uploaded putOverwriteWithProgress(
            InputStream in, String bucket, String key, long limit, OverwriteOptions options,
            ProgressListener progress)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        check(options.expectedSizeBytes() == null || options.expectedSizeBytes() > 0, "Invalid expected ZIP size");
        return upload(
                in,
                bucket,
                key,
                limit,
                progress,
                ExistingObjectPolicy.overwrite(),
                new UploadOptions(
                        options.expectedMd5() == null
                                ? ChecksumVerifier.none()
                                : ChecksumVerifier.md5(options.expectedMd5()),
                        null,
                        options.tagging(),
                        options.expectedSizeBytes(),
                        options.expectedMd5() == null
                                ? null
                                : Map.of(MD5_METADATA_KEY, options.expectedMd5())));
    }

    public static String checksumKey(String key) {
        return KeyLayout.checksumKey(key);
    }

    private Uploaded upload(
            InputStream in,
            String bucket,
            String key,
            long limit,
            ProgressListener progress,
            ExistingObjectPolicy policy,
            UploadOptions options)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        return uploader.upload(in, new ObjectTarget(bucket, key), limit, streamer(progress), policy, options);
    }

    private PartStreamer streamer(ProgressListener progress) {
        if (progress == null) {
            return new SequentialPartStreamer(multipart, remaining, settings.partSizeBytes());
        }
        return new PipelinedPartStreamer(
                multipart, remaining, settings.pipelinedPartSizeBytes(), settings.parallelUploads(), progress);
    }
}
