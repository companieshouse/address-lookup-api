package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import java.util.List;
import java.util.Optional;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectTaggingRequest;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.Tag;

/** {@link LandingSource} backed by S3 through the VPC gateway endpoint. */
final class S3LandingSource implements LandingSource {
    private final S3Client s3;

    S3LandingSource(S3Client s3) {
        this.s3 = s3;
    }

    @Override
    public List<String> listKeys(String bucket, String prefix) {
        return s3.listObjectsV2Paginator(r -> r.bucket(bucket).prefix(prefix)).contents().stream()
                .map(S3Object::key)
                .toList();
    }

    @Override
    public Optional<String> scanStatus(String bucket, String key) {
        return s3.getObjectTagging(GetObjectTaggingRequest.builder().bucket(bucket).key(key).build()).tagSet().stream()
                .filter(tag -> SCAN_STATUS_TAG.equals(tag.key()))
                .map(Tag::value)
                .findFirst();
    }
}
