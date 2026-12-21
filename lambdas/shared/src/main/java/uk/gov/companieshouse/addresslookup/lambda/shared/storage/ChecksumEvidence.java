package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;
import static uk.gov.companieshouse.addresslookup.lambda.shared.storage.ObjectTarget.BUCKET_FIELD;
import static uk.gov.companieshouse.addresslookup.lambda.shared.storage.ObjectTarget.KEY_FIELD;

import java.io.IOException;
import java.util.Map;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/** Stores checksum evidence (version, MD5, SHA-256, size) separately from the uploaded object. */
final class ChecksumEvidence {
    private static final Logger LOG = LoggerFactory.getLogger(ChecksumEvidence.class.getName());

    private final S3Client s3;

    ChecksumEvidence(S3Client s3) {
        this.s3 = s3;
    }

    /**
     * Writes the evidence next to the object. Unless the policy overwrites, it writes only if no
     * evidence exists yet, and the policy decides whether existing evidence is acceptable.
     */
    void save(ObjectTarget target, StreamingS3.Uploaded uploaded, ExistingObjectPolicy policy) throws IOException {
        String checksumKey = KeyLayout.checksumKey(target.key());
        String evidence = JSON.writeValueAsString(evidenceOf(target, uploaded));
        try {
            if (policy.overwritesExisting()) {
                s3.putObject(b -> b.bucket(target.bucket()).key(checksumKey), RequestBody.fromString(evidence));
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

    private static Map<String, Object> evidenceOf(ObjectTarget target, StreamingS3.Uploaded uploaded) {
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
}
