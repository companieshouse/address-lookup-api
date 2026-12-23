package uk.gov.companieshouse.addresslookup.lambda.shared.testsupport;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.function.Consumer;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.GetObjectTaggingRequest;
import software.amazon.awssdk.services.s3.model.GetObjectTaggingResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.Tag;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

/**
 * Minimal in-memory S3 used by unit tests. Buckets are ignored: objects are addressed by key only.
 * Supports the subset of operations used by the acquisition lambdas.
 */
public final class FakeS3 {
    public final Map<String, byte[]> objects = new LinkedHashMap<>();
    public final Map<String, Upload> uploads = new HashMap<>();
    public final List<String> completedKeys = new ArrayList<>();

    /**
     * Every read request in order — "list &lt;prefix&gt;", "head &lt;key&gt;", "get &lt;key&gt;@&lt;versionId&gt;"
     * or "tag &lt;key&gt;@&lt;versionId&gt;" — for prefix-isolation and version-pinning assertions.
     */
    public final List<String> reads = new ArrayList<>();

    /** GuardDuty scan status by object key; objects without an entry have no scan tag yet. */
    public final Map<String, String> scanStatus = new HashMap<>();

    /** Version id returned by headObject; defaults to {@link #DEFAULT_VERSION}. */
    public final Map<String, String> versions = new HashMap<>();

    /** LastModified per key in listings; a key without one lists without a time. */
    public final Map<String, Instant> lastModified = new HashMap<>();

    /** Tagging set on multipart uploads, by object key once completed. */
    public final Map<String, String> tagging = new HashMap<>();

    private final Map<String, String> uploadTagging = new HashMap<>();

    /** User metadata (x-amz-meta-*) by object key, returned by headObject. */
    public final Map<String, Map<String, String>> metadata = new HashMap<>();

    private final Map<String, Map<String, String>> uploadMetadata = new HashMap<>();

    /** Number of upcoming putObject calls to reject with 412, simulating a concurrent writer. */
    public int putConflicts;

    /** When set, putObject fails with this HTTP status. */
    public Integer putErrorStatus;

    /** When set, headObject fails with this HTTP status, simulating a transient S3 failure. */
    public Integer headErrorStatus;

    /** Per-key headObject failures, e.g. 404 for an object that does not exist yet. */
    public final Map<String, Integer> headErrorStatusByKey = new HashMap<>();

    public int uploadCounter;
    public int abortedUploads;

    public static final String DEFAULT_VERSION = "v1";

    public S3Client client() {
        return (S3Client) Proxy.newProxyInstance(
                S3Client.class.getClassLoader(),
                new Class<?>[]{S3Client.class},
                (proxy, method, args) -> invoke(method.getName(), args));
    }

    private Object invoke(String method, Object[] args) throws Exception {
        return switch (method) {
            case "serviceName" -> "s3";
            case "close" -> null;
            case "listObjectsV2" -> listObjects(listObjectsRequest(args[0]));
            case "getObject" -> getObject(getObjectRequest(args[0]));
            case "headObject" -> headObject(headObjectRequest(args[0]));
            case "getObjectTagging" -> getObjectTagging(getObjectTaggingRequest(args[0]));
            case "createMultipartUpload" ->
                createMultipartUpload(createMultipartUploadRequest(args[0]));
            case "uploadPart" -> uploadPart(uploadPartRequest(args[0]), (RequestBody) args[1]);
            case "completeMultipartUpload" ->
                completeMultipartUpload(completeMultipartUploadRequest(args[0]));
            case "abortMultipartUpload" ->
                abortMultipartUpload(abortMultipartUploadRequest(args[0]));
            case "putObject" -> putObject(putObjectRequest(args[0]), (RequestBody) args[1]);
            default -> throw new UnsupportedOperationException(method);
        };
    }

    private ListObjectsV2Response listObjects(ListObjectsV2Request request) {
        reads.add("list " + request.prefix());
        var matches =
                objects.keySet().stream()
                        .filter(k -> k.startsWith(request.prefix()))
                        .filter(
                                k -> request.startAfter() == null
                                        || k.compareTo(request.startAfter()) > 0)
                        .sorted()
                        .limit(request.maxKeys() == null ? Long.MAX_VALUE : request.maxKeys())
                        .map(k -> S3Object.builder().key(k).lastModified(lastModified.get(k)).build())
                        .toList();
        return ListObjectsV2Response.builder().contents(matches).build();
    }

    private ResponseInputStream<GetObjectResponse> getObject(GetObjectRequest request) {
        reads.add("get " + request.key() + "@" + request.versionId());
        byte[] bytes = objects.get(request.key());
        if (bytes == null)
            throw S3Exception.builder().statusCode(404).message("Not found").build();
        int start = 0;
        int end = bytes.length - 1;
        String contentRange = null;
        if (request.range() != null) {
            var range = java.util.regex.Pattern.compile("bytes=(\\d+)-(\\d+)")
                    .matcher(request.range());
            if (!range.matches())
                throw new IllegalArgumentException("Invalid S3 range");
            start = Math.toIntExact(Long.parseLong(range.group(1)));
            end = Math.toIntExact(Long.parseLong(range.group(2)));
            if (start > end || end >= bytes.length)
                throw S3Exception.builder().statusCode(416).message("Invalid range").build();
            contentRange = "bytes " + start + "-" + end + "/" + bytes.length;
        }
        return new ResponseInputStream<>(
                GetObjectResponse.builder().eTag(etag(bytes))
                        .versionId(versions.getOrDefault(request.key(), DEFAULT_VERSION))
                        .contentRange(contentRange).build(),
                AbortableInputStream.create(new ByteArrayInputStream(bytes, start, end - start + 1)));
    }

    private HeadObjectResponse headObject(HeadObjectRequest request) {
        reads.add("head " + request.key());
        if (headErrorStatus != null)
            throw S3Exception.builder().statusCode(headErrorStatus).message("error").build();
        Integer keyStatus = headErrorStatusByKey.get(request.key());
        if (keyStatus != null)
            throw S3Exception.builder().statusCode(keyStatus).message("error").build();
        byte[] bytes = objects.get(request.key());
        return HeadObjectResponse.builder()
                .versionId(versions.getOrDefault(request.key(), DEFAULT_VERSION))
                .contentLength(bytes == null ? 0L : (long) bytes.length)
                .eTag(bytes == null ? null : etag(bytes))
                .metadata(metadata.getOrDefault(request.key(), Map.of()))
                .build();
    }

    private GetObjectTaggingResponse getObjectTagging(GetObjectTaggingRequest request) {
        reads.add("tag " + request.key() + "@" + request.versionId());
        String status = scanStatus.get(request.key());
        var tags =
                status == null
                        ? List.<Tag>of()
                        : List.of(
                                Tag.builder()
                                        .key("GuardDutyMalwareScanStatus")
                                        .value(status)
                                        .build());
        return GetObjectTaggingResponse.builder().tagSet(tags).build();
    }

    private CreateMultipartUploadResponse createMultipartUpload(
            CreateMultipartUploadRequest request) {
        String uploadId = "upload-" + (++uploadCounter);
        uploads.put(uploadId, new Upload(request.key()));
        if (request.tagging() != null) {
            uploadTagging.put(uploadId, request.tagging());
        }
        uploadMetadata.put(uploadId, Map.copyOf(request.metadata()));
        return CreateMultipartUploadResponse.builder().uploadId(uploadId).build();
    }

    private UploadPartResponse uploadPart(UploadPartRequest request, RequestBody body)
            throws Exception {
        uploads.get(request.uploadId()).parts.put(request.partNumber(), read(body));
        return UploadPartResponse.builder().eTag("etag-" + request.partNumber()).build();
    }

    private CompleteMultipartUploadResponse completeMultipartUpload(
            CompleteMultipartUploadRequest request) {
        if ("*".equals(request.ifNoneMatch()) && objects.containsKey(request.key()))
            throw S3Exception.builder().statusCode(412).message("exists").build();
        Upload upload = uploads.remove(request.uploadId());
        String objectTagging = uploadTagging.remove(request.uploadId());
        if (objectTagging != null) {
            tagging.put(upload.key, objectTagging);
        }
        byte[] combined =
                upload.parts.values().stream()
                        .reduce(
                                new byte[0],
                                (a, b) -> {
                                    byte[] out = Arrays.copyOf(a, a.length + b.length);
                                    System.arraycopy(b, 0, out, a.length, b.length);
                                    return out;
                                });
        objects.put(upload.key, combined);
        metadata.put(upload.key, uploadMetadata.remove(request.uploadId()));
        completedKeys.add(upload.key);
        String version = "version-" + completedKeys.size();
        versions.put(upload.key, version);
        return CompleteMultipartUploadResponse.builder().versionId(version).build();
    }

    private AbortMultipartUploadResponse abortMultipartUpload(AbortMultipartUploadRequest request) {
        uploads.remove(request.uploadId());
        uploadMetadata.remove(request.uploadId());
        abortedUploads++;
        return AbortMultipartUploadResponse.builder().build();
    }

    private PutObjectResponse putObject(PutObjectRequest request, RequestBody body)
            throws Exception {
        if (putErrorStatus != null)
            throw S3Exception.builder().statusCode(putErrorStatus).message("error").build();
        if (putConflicts > 0) {
            putConflicts--;
            throw S3Exception.builder().statusCode(412).message("conflict").build();
        }
        if ("*".equals(request.ifNoneMatch()) && objects.containsKey(request.key()))
            throw S3Exception.builder().statusCode(412).message("exists").build();
        if (request.ifMatch() != null
                && (!objects.containsKey(request.key())
                        || !request.ifMatch().equals(etag(objects.get(request.key())))))
            throw S3Exception.builder().statusCode(412).message("etag mismatch").build();
        objects.put(request.key(), read(body));
        // A new object version has only the metadata of its own request.
        metadata.put(request.key(), Map.copyOf(request.metadata()));
        return PutObjectResponse.builder().versionId("put-version").build();
    }

    private static String etag(byte[] bytes) {
        return "etag-" + Arrays.hashCode(bytes);
    }

    private static byte[] read(RequestBody body) throws Exception {
        try (var in = body.contentStreamProvider().newStream()) {
            return in.readAllBytes();
        }
    }

    @SuppressWarnings("unchecked")
    private static ListObjectsV2Request listObjectsRequest(Object arg) {
        if (arg instanceof ListObjectsV2Request request)
            return request;
        var builder = ListObjectsV2Request.builder();
        ((Consumer<ListObjectsV2Request.Builder>) arg).accept(builder);
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static GetObjectRequest getObjectRequest(Object arg) {
        if (arg instanceof GetObjectRequest request)
            return request;
        var builder = GetObjectRequest.builder();
        ((Consumer<GetObjectRequest.Builder>) arg).accept(builder);
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static HeadObjectRequest headObjectRequest(Object arg) {
        if (arg instanceof HeadObjectRequest request)
            return request;
        var builder = HeadObjectRequest.builder();
        ((Consumer<HeadObjectRequest.Builder>) arg).accept(builder);
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static GetObjectTaggingRequest getObjectTaggingRequest(Object arg) {
        if (arg instanceof GetObjectTaggingRequest request)
            return request;
        var builder = GetObjectTaggingRequest.builder();
        ((Consumer<GetObjectTaggingRequest.Builder>) arg).accept(builder);
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static CreateMultipartUploadRequest createMultipartUploadRequest(Object arg) {
        if (arg instanceof CreateMultipartUploadRequest request)
            return request;
        var builder = CreateMultipartUploadRequest.builder();
        ((Consumer<CreateMultipartUploadRequest.Builder>) arg).accept(builder);
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static UploadPartRequest uploadPartRequest(Object arg) {
        if (arg instanceof UploadPartRequest request)
            return request;
        var builder = UploadPartRequest.builder();
        ((Consumer<UploadPartRequest.Builder>) arg).accept(builder);
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static CompleteMultipartUploadRequest completeMultipartUploadRequest(Object arg) {
        if (arg instanceof CompleteMultipartUploadRequest request)
            return request;
        var builder = CompleteMultipartUploadRequest.builder();
        ((Consumer<CompleteMultipartUploadRequest.Builder>) arg).accept(builder);
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static AbortMultipartUploadRequest abortMultipartUploadRequest(Object arg) {
        if (arg instanceof AbortMultipartUploadRequest request)
            return request;
        var builder = AbortMultipartUploadRequest.builder();
        ((Consumer<AbortMultipartUploadRequest.Builder>) arg).accept(builder);
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static PutObjectRequest putObjectRequest(Object arg) {
        if (arg instanceof PutObjectRequest request)
            return request;
        var builder = PutObjectRequest.builder();
        ((Consumer<PutObjectRequest.Builder>) arg).accept(builder);
        return builder.build();
    }

    public record Upload(String key, Map<Integer, byte[]> parts) {
        Upload(String key) {
            this(key, new ConcurrentSkipListMap<>());
        }
    }
}
