package uk.gov.companieshouse.addresslookup.lambda.download.discovery;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Map;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.AcquisitionProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.PermanentFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.TransientFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/** Repository of the COU version cursor (active.json) of each package, in the control bucket. */
final class VersionCursorStore {
    private static final Logger LOG = LoggerFactory.getLogger(VersionCursorStore.class.getName());
    private static final String MISSING_CURSOR_FILE_MESSAGE =
            "The active.json Cursor file could not be found in the S3 bucket.";

    private final S3Client s3;
    private final AcquisitionProperties properties;
    private final ObjectMapper objectMapper;

    VersionCursorStore(S3Client s3, AcquisitionProperties properties, ObjectMapper objectMapper) {
        this.s3 = s3;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    VersionCursor read(String packageId) throws PermanentFailureException {
        ResponseInputStream<GetObjectResponse> response =
                s3.getObject(
                        GetObjectRequest.builder()
                                .bucket(properties.controlBucket())
                                .key(KeyLayout.downloadCursorKey(packageId))
                                .build());
        check(
                response != null,
                () -> PermanentFailureException.builder().description(MISSING_CURSOR_FILE_MESSAGE).build());
        try {
            return objectMapper.readValue(response, VersionCursor.class);
        } catch (IOException e) {
            throw PermanentFailureException.builder()
                    .description("Failed to parse Version Cursor")
                    .cause(e)
                    .build();
        }
    }

    void save(VersionCursor cursor) throws PermanentFailureException, TransientFailureException {
        String bucket = properties.controlBucket();
        String key = KeyLayout.downloadCursorKey(cursor.dataPackageId());
        try {
            s3.putObject(
                    PutObjectRequest.builder()
                            .bucket(bucket)
                            .key(key)
                            .contentType("application/json")
                            .build(),
                    RequestBody.fromString(objectMapper.writeValueAsString(cursor)));
        } catch (S3Exception e) {
            LOG.error("Failed to save to S3", Map.of("bucket", bucket, "key", key));
            throw TransientFailureException.builder()
                    .description(String.format("Failed to save to S3, bucket [%s], key[%s]", bucket, key))
                    .cause(e)
                    .build();
        } catch (JsonProcessingException e) {
            LOG.error("Failed parse payload", Map.of("payload", cursor));
            throw PermanentFailureException.builder()
                    .description(String.format("Failed parse payload [%s]", cursor))
                    .cause(e)
                    .build();
        }
    }
}
