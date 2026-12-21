package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;
import static uk.gov.companieshouse.addresslookup.lambda.shared.storage.ObjectTarget.BUCKET_FIELD;
import static uk.gov.companieshouse.addresslookup.lambda.shared.storage.ObjectTarget.KEY_FIELD;

import java.io.IOException;
import java.io.InputStream;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.StreamingS3.ChecksumMismatchException;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.StreamingS3.ExistingObjectVerificationException;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.StreamingS3.SizeMismatchException;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.StreamingS3.Uploaded;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/**
 * The multipart upload lifecycle: create, stream the parts, verify, complete, save checksum
 * evidence. Any failure aborts the upload, so an incomplete object never becomes readable.
 */
final class MultipartUploader {
    private static final Logger LOG = LoggerFactory.getLogger(MultipartUploader.class.getName());

    /** The SHA-256 and size a recovered object must match before it completes. */
    record RecoveryExpectation(String sha256, long bytes) {}

    /** Checks before completion, and the tags and user metadata set when the upload is created. */
    record UploadOptions(
            ChecksumVerifier supplier,
            RecoveryExpectation recovery,
            String tagging,
            Long expectedSizeBytes,
            Map<String, String> metadata) {
        UploadOptions(ChecksumVerifier supplier, RecoveryExpectation recovery) {
            this(supplier, recovery, null, null, null);
        }
    }

    private final MultipartS3 multipart;
    private final ChecksumEvidence evidence;

    MultipartUploader(MultipartS3 multipart, ChecksumEvidence evidence) {
        this.multipart = multipart;
        this.evidence = evidence;
    }

    Uploaded upload(
            InputStream in,
            ObjectTarget target,
            long limit,
            PartStreamer streamer,
            ExistingObjectPolicy policy,
            UploadOptions options)
            throws IOException,
            NoSuchAlgorithmException,
            ChecksumMismatchException,
            ExistingObjectVerificationException {
        String uploadId = multipart.create(target, options.tagging(), options.metadata());
        LOG.info("Multipart upload started", target.logFields());

        try {
            var streamed = streamer.stream(in, target, uploadId, limit);
            verifyBeforeCompletion(target, streamed, options);

            long completeStarted = System.nanoTime();
            String version = complete(target, uploadId, streamed, policy);
            LOG.info("Multipart upload assembled", timedLogFields(target, "complete_ms", completeStarted));

            var uploaded = new Uploaded(target.key(), version, streamed.sha256(), streamed.md5(), streamed.bytes());
            long evidenceStarted = System.nanoTime();
            evidence.save(target, uploaded, policy);
            LOG.info("Checksum evidence saved", timedLogFields(target, "evidence_ms", evidenceStarted));
            return uploaded;
        } catch (Exception e) {
            abortIncompleteUpload(target, uploadId, e);
            throw e;
        }
    }

    private static void verifyBeforeCompletion(ObjectTarget target, StreamedParts streamed, UploadOptions options)
            throws SizeMismatchException, ChecksumMismatchException {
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
    }

    private String complete(ObjectTarget target, String uploadId, StreamedParts streamed, ExistingObjectPolicy policy)
            throws ExistingObjectVerificationException {
        try {
            return multipart.complete(target, uploadId, streamed.parts(), policy.overwritesExisting());
        } catch (S3Exception e) {
            if (!ReleaseStore.isPreconditionFailed(e)) {
                throw e;
            }
            return policy.resolveObjectConflict(target, uploadId, streamed.sha256(), e);
        }
    }

    // Best effort cleanup: incomplete multipart uploads should not become readable objects.
    private void abortIncompleteUpload(ObjectTarget target, String uploadId, Exception failure) {
        LOG.error("Multipart upload failed", failure, target.logFields());
        try {
            multipart.abort(target, uploadId);
            LOG.info("Incomplete multipart upload cleaned up", target.logFields());
        } catch (Exception abortFailure) {
            LOG.error("Incomplete multipart upload cleanup failed", abortFailure, target.logFields());
        }
    }

    private static Map<String, Object> timedLogFields(ObjectTarget target, String field, long startedNanos) {
        return Map.of(
                BUCKET_FIELD, target.bucket(), KEY_FIELD, target.key(), field, (System.nanoTime() - startedNanos) / 1_000_000);
    }
}
