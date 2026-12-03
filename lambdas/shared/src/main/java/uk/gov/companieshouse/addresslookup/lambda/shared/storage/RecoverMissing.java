package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

/** Replaces stale checksum evidence only after the pinned source matches the recorded bytes. */
final class RecoverMissing implements ExistingObjectPolicy {
    private static final int MAX_EVIDENCE_BYTES = 1 << 20;

    private final S3Client s3;
    private final ReleaseStore store;
    private final String previousVersion;
    private final String sha256;
    private final long bytes;
    private final boolean allowExisting;

    RecoverMissing(S3Client s3, ReleaseStore store, String previousVersion,
                   String sha256, long bytes, boolean allowExisting) {
        this.s3 = s3;
        this.store = store;
        this.previousVersion = previousVersion;
        this.sha256 = sha256;
        this.bytes = bytes;
        this.allowExisting = allowExisting;
    }

    @Override
    public String resolveObjectConflict(ObjectTarget target, String uploadId, String actualSha256,
                                        S3Exception conflict)
            throws StreamingS3.ExistingObjectVerificationException {
        if (!allowExisting) throw conflict;
        return ExistingObjectPolicy.reuseIfIdentical(s3, store)
                .resolveObjectConflict(target, uploadId, actualSha256, conflict);
    }

    @Override
    public void resolveEvidenceConflict(ObjectTarget target, String checksumKey,
                                        String evidence, S3Exception conflict)
            throws IOException {
        // Evidence and ETag come from one GET, so the conditional PUT replaces exactly what was validated.
        JsonNode recorded = null;
        String etag = null;
        try (var in = s3.getObject(GetObjectRequest.builder()
                .bucket(target.bucket()).key(checksumKey).build())) {
            etag = in.response().eTag();
            byte[] body = in.readNBytes(MAX_EVIDENCE_BYTES + 1);
            check(body.length <= MAX_EVIDENCE_BYTES, "Checksum evidence too large: " + checksumKey);
            recorded = JSON.readTree(body);
        } catch (S3Exception e) {
            if (e.statusCode() != 404) throw e;
        }
        check(recorded != null, "Missing checksum evidence during recovery: " + checksumKey);
        if (JSON.readTree(evidence).equals(recorded)) return;
        check(target.bucket().equals(recorded.path("bucket").asText())
                && target.key().equals(recorded.path("key").asText())
                && previousVersion.equals(recorded.path("versionId").asText())
                && sha256.equals(recorded.path("sha256").asText())
                && bytes == recorded.path("bytes").asLong(-1),
            "Existing checksum evidence changed during recovery: " + checksumKey);
        check(etag != null, "Checksum evidence has no ETag: " + checksumKey);
        s3.putObject(PutObjectRequest.builder().bucket(target.bucket()).key(checksumKey)
                .ifMatch(etag).build(), RequestBody.fromString(evidence));
    }
}
