package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

final class RecoverMissingTest {
    private static final ObjectTarget TARGET = new ObjectTarget("bucket", "key.csv");
    private static final String CHECKSUM_KEY = "key.csv.sha256.json";
    private static final String SHA = "a".repeat(64);
    private static final String EVIDENCE = evidence("v1");

    private final S3Client s3 = mock(S3Client.class);
    private final S3Exception conflict = (S3Exception) S3Exception.builder().statusCode(412).build();

    @Test
    void objectConflictIsRethrownWhenExistingObjectsAreNotAllowed() {
        var policy = policy(false);

        assertSame(conflict, assertThrows(S3Exception.class,
                () -> policy.resolveObjectConflict(TARGET, "upload", SHA, conflict)));
    }

    @Test
    void identicalEvidenceIsLeftUntouched() throws Exception {
        stubEvidence(EVIDENCE);

        policy(true).resolveEvidenceConflict(TARGET, CHECKSUM_KEY, EVIDENCE, conflict);

        verify(s3, never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    void staleEvidenceForThePinnedVersionIsReplacedWithConditionalPut() throws Exception {
        stubEvidence(evidence("v1").replace("\"bytes\":3", "\"bytes\":3, \"extra\":true"));

        policy(true).resolveEvidenceConflict(TARGET, CHECKSUM_KEY, evidence("v1"), conflict);

        verify(s3).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    void evidenceForAnotherVersionIsRejected() {
        stubEvidence(evidence("other"));

        var policy = policy(true);

        var failure = assertThrows(IllegalArgumentException.class,
                () -> policy.resolveEvidenceConflict(TARGET, CHECKSUM_KEY, EVIDENCE, conflict));

        assertEquals("Existing checksum evidence changed during recovery: " + CHECKSUM_KEY, failure.getMessage());
    }

    @Test
    void missingEvidenceIsRejected() {
        when(s3.getObject(any(GetObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(404).build());

        var policy = policy(true);

        var failure = assertThrows(IllegalArgumentException.class,
                () -> policy.resolveEvidenceConflict(TARGET, CHECKSUM_KEY, EVIDENCE, conflict));

        assertEquals("Missing checksum evidence during recovery: " + CHECKSUM_KEY, failure.getMessage());
    }

    @Test
    void nonNotFoundReadErrorsPropagate() {
        var denied = S3Exception.builder().statusCode(403).build();
        when(s3.getObject(any(GetObjectRequest.class))).thenThrow(denied);

        var policy = policy(true);

        assertSame(denied, assertThrows(S3Exception.class,
                () -> policy.resolveEvidenceConflict(TARGET, CHECKSUM_KEY, EVIDENCE, conflict)));
    }

    private RecoverMissing policy(boolean allowExisting) {
        return new RecoverMissing(s3, mock(ReleaseStore.class), "v1", SHA, 3, allowExisting);
    }

    private void stubEvidence(String json) {
        var response = GetObjectResponse.builder().eTag("etag").build();
        when(s3.getObject(any(GetObjectRequest.class))).thenReturn(new ResponseInputStream<>(response,
                AbortableInputStream.create(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)))));
    }

    private static String evidence(String version) {
        return "{\"bucket\":\"bucket\",\"key\":\"key.csv\",\"versionId\":\"" + version + "\",\"sha256\":\"" + SHA
                + "\",\"bytes\":3}";
    }
}
