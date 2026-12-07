package uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/** Persists the FULL unpack state document in S3 using ETag-guarded writes. */
public final class UnpackStateStore {
    private static final int MAX_STATE_BYTES = 1024 * 1024;

    public record State(ObjectNode value, String stateTag) {}

    private final S3Client s3;
    private final String bucket;
    private final String key;

    public UnpackStateStore(S3Client s3, String bucket, String key) {
        this.s3 = s3;
        this.bucket = bucket;
        this.key = key;
    }

    public State read() throws IOException {
        var objects =
                s3.listObjectsV2(
                        ListObjectsV2Request.builder().bucket(bucket).prefix(key).maxKeys(1).build());
        if (objects.contents().stream().noneMatch(object -> key.equals(object.key())))
            return null;
        try (var input = s3.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build())) {
            byte[] bytes = input.readNBytes(MAX_STATE_BYTES + 1);
            check(bytes.length <= MAX_STATE_BYTES, "FULL unpack state exceeds 1 MiB");
            JsonNode value = JSON.readTree(bytes);
            check(value instanceof ObjectNode, "Invalid FULL unpack state");
            String stateTag = input.response().eTag();
            check(stateTag != null, "FULL unpack state has no ETag");
            return new State((ObjectNode) value, stateTag);
        }
    }

    /** Writes the initial document, failing if one already exists. */
    public State create(ObjectNode initial) throws IOException {
        s3.putObject(
                PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .ifNoneMatch("*")
                        .contentType("application/json")
                        .build(),
                RequestBody.fromString(initial.toString()));
        return require();
    }

    public State save(State state) throws IOException {
        s3.putObject(
                PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .ifMatch(state.stateTag())
                        .contentType("application/json")
                        .build(),
                RequestBody.fromString(state.value().toString()));
        return require();
    }

    private State require() throws IOException {
        State state = read();
        if (state == null) {
            throw new IllegalStateException("FULL unpack state is unreadable after write: " + key);
        }
        return state;
    }
}
