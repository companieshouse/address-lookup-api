package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompletedPart;

/** Adapter over the S3 multipart API: create, upload a part, complete and abort. */
final class MultipartS3 {
    private static final String S3_VERSIONING_MESSAGE = "S3 versioning must be enabled";

    private final S3Client s3;

    MultipartS3(S3Client s3) {
        this.s3 = s3;
    }

    String create(ObjectTarget target, String tagging, Map<String, String> metadata) {
        return s3.createMultipartUpload(
                b -> b.bucket(target.bucket()).key(target.key()).tagging(tagging).metadata(metadata))
                .uploadId();
    }

    CompletedPart uploadPart(ObjectTarget target, String uploadId, int partNumber, byte[] bytes, int length) {
        var response =
                s3.uploadPart(
                        b -> b.bucket(target.bucket())
                                .key(target.key())
                                .uploadId(uploadId)
                                .partNumber(partNumber)
                                .contentLength((long) length),
                        // An upload may retry the body; reuse the immutable part without copying it.
                        RequestBody.fromContentProvider(
                                () -> new ByteArrayInputStream(bytes, 0, length),
                                length,
                                "application/octet-stream"));
        return CompletedPart.builder().partNumber(partNumber).eTag(response.eTag()).build();
    }

    /**
     * Completes the upload and returns the new version. Unless {@code overwrite}, it completes only
     * if no object exists at the key (If-None-Match: *); S3 then answers 412 for an existing object.
     */
    String complete(ObjectTarget target, String uploadId, List<CompletedPart> parts, boolean overwrite) {
        var result =
                overwrite
                        ? s3.completeMultipartUpload(b -> b.bucket(target.bucket())
                                .key(target.key())
                                .uploadId(uploadId)
                                .multipartUpload(m -> m.parts(parts)))
                        : s3.completeMultipartUpload(b -> b.bucket(target.bucket())
                                .key(target.key())
                                .uploadId(uploadId)
                                .ifNoneMatch("*")
                                .multipartUpload(m -> m.parts(parts)));
        return requireVersioned(result.versionId());
    }

    void abort(ObjectTarget target, String uploadId) {
        s3.abortMultipartUpload(b -> b.bucket(target.bucket()).key(target.key()).uploadId(uploadId));
    }

    static String requireVersioned(String version) {
        check(version != null && !"null".equals(version), S3_VERSIONING_MESSAGE);
        return version;
    }
}
