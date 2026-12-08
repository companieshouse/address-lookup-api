package uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.Member;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.MemberCheckpoint;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.ReleaseStore;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.StreamingS3;
import uk.gov.companieshouse.addresslookup.lambda.shared.testsupport.FakeS3;

final class PriorMemberResolverTest {
    private static final String BUCKET = "b";
    private static final String KEY = "out/ds.csv";
    private static final String SHA = "a".repeat(64);

    private FakeS3 fake;
    private StubCheckpoint checkpoint;
    private PriorMemberResolver resolver;

    @BeforeEach
    void setUp() {
        fake = new FakeS3();
        S3Client s3 = spy(fake.client());
        doAnswer(
                invocation -> {
                    HeadObjectRequest request = invocation.getArgument(0);
                    if (request.key().equals(KEY) && !fake.objects.containsKey(KEY)) {
                        throw S3Exception.builder().statusCode(404).build();
                    }
                    if (request.key().equals("boom")) {
                        throw S3Exception.builder().statusCode(500).build();
                    }
                    return fake.client().headObject(request);
                })
                .when(s3)
                .headObject(any(HeadObjectRequest.class));
        checkpoint = new StubCheckpoint();
        resolver = new PriorMemberResolver(new ReleaseStore(s3), BUCKET, checkpoint);
    }

    private void evidence(String version, long bytes, String sha) {
        String json =
                "{\"bucket\":\"%s\",\"key\":\"%s\",\"bytes\":%d,\"versionId\":\"%s\",\"sha256\":\"%s\"}"
                        .formatted(BUCKET, KEY, bytes, version, sha);
        fake.objects.put(StreamingS3.checksumKey(KEY), json.getBytes(StandardCharsets.UTF_8));
    }

    private static Member load(String version, long bytes) {
        return new Member("LOAD", bytes, KEY, version, SHA);
    }

    @Test
    void unknownMemberHasNoPrior() throws Exception {
        var prior = resolver.resolve("ds.csv", KEY, EntryAction.LOAD);
        assertNull(prior.member());
        assertFalse(prior.checkpointed());
    }

    @Test
    void adoptsExistingOutputEvidenceWhenNotCheckpointed() throws Exception {
        fake.objects.put(KEY, new byte[]{1});
        fake.versions.put(KEY, "v2");
        evidence("v2", 5, SHA);
        var prior = resolver.resolve("ds.csv", KEY, EntryAction.LOAD);
        assertEquals(load("v2", 5), prior.member());
        assertFalse(prior.checkpointed());
        assertFalse(prior.recovering());
    }

    @Test
    void checkpointedMemberWithUnchangedOutputIsSkipped() throws Exception {
        fake.objects.put(KEY, new byte[]{1});
        fake.versions.put(KEY, "v2");
        checkpoint.members.put("ds.csv", load("v2", 5));
        var prior = resolver.resolve("ds.csv", KEY, EntryAction.LOAD);
        assertTrue(prior.checkpointed());
    }

    @Test
    void skippedMemberReturnsCheckpointWithoutTouchingOutput() throws Exception {
        var skip = new Member("SKIP", 7, null, null, null);
        checkpoint.members.put("ds_skip.csv", skip);
        assertSame(skip, resolver.resolve("ds_skip.csv", KEY, EntryAction.SKIP).member());
    }

    @Test
    void rejectsCheckpointWithDifferentAction() {
        checkpoint.members.put("ds.csv", new Member("EXTRACT_ONLY", 5, KEY, "v2", SHA));
        assertThrows(
                IllegalArgumentException.class, () -> resolver.resolve("ds.csv", KEY, EntryAction.LOAD));
    }

    @Test
    void rejectsSkipCheckpointCarryingOutput() {
        checkpoint.members.put("ds.csv", new Member("SKIP", 5, KEY, "v2", SHA));
        assertThrows(
                IllegalArgumentException.class, () -> resolver.resolve("ds.csv", KEY, EntryAction.SKIP));
    }

    @Test
    void rejectsCheckpointWithMalformedChecksum() {
        checkpoint.members.put("ds.csv", new Member("LOAD", 5, KEY, "v2", "xyz"));
        assertThrows(
                IllegalArgumentException.class, () -> resolver.resolve("ds.csv", KEY, EntryAction.LOAD));
    }

    @Test
    void rejectsCheckpointForDifferentOutputKey() {
        checkpoint.members.put("ds.csv", new Member("LOAD", 5, "other", "v2", SHA));
        assertThrows(
                IllegalArgumentException.class, () -> resolver.resolve("ds.csv", KEY, EntryAction.LOAD));
    }

    @Test
    void missingOutputMarksMemberRecovering() throws Exception {
        checkpoint.members.put("ds.csv", load("v2", 5));
        var prior = resolver.resolve("ds.csv", KEY, EntryAction.LOAD);
        assertTrue(prior.recovering());
        assertFalse(prior.checkpointed());
        assertTrue(checkpoint.recovering.contains("ds.csv"));
    }

    @Test
    void changedOutputWithoutRecoveryIsRejected() {
        fake.objects.put(KEY, new byte[]{1});
        fake.versions.put(KEY, "v3");
        checkpoint.members.put("ds.csv", load("v2", 5));
        assertThrows(
                IllegalArgumentException.class, () -> resolver.resolve("ds.csv", KEY, EntryAction.LOAD));
    }

    @Test
    void recoveredOutputMatchingCheckpointIsAccepted() throws Exception {
        fake.objects.put(KEY, new byte[]{1});
        fake.versions.put(KEY, "v3");
        evidence("v3", 5, SHA);
        checkpoint.members.put("ds.csv", load("v2", 5));
        checkpoint.recovering.add("ds.csv");
        var prior = resolver.resolve("ds.csv", KEY, EntryAction.LOAD);
        assertEquals("v3", prior.member().versionId());
        assertFalse(prior.recovering());
        assertTrue(prior.previouslyRecovering());
    }

    @Test
    void recoveredOutputWithDifferentContentIsRejected() {
        fake.objects.put(KEY, new byte[]{1});
        fake.versions.put(KEY, "v3");
        evidence("v3", 6, SHA);
        checkpoint.members.put("ds.csv", load("v2", 5));
        checkpoint.recovering.add("ds.csv");
        assertThrows(
                IllegalArgumentException.class, () -> resolver.resolve("ds.csv", KEY, EntryAction.LOAD));
    }

    @Test
    void rejectsEvidenceForAnotherObject() {
        fake.objects.put(
                StreamingS3.checksumKey(KEY),
                "{\"bucket\":\"x\",\"key\":\"y\",\"bytes\":1,\"versionId\":\"v\",\"sha256\":\"s\"}"
                        .getBytes(StandardCharsets.UTF_8));
        assertThrows(
                IllegalArgumentException.class, () -> resolver.resolve("ds.csv", KEY, EntryAction.LOAD));
    }

    @Test
    void propagatesUnexpectedStorageFailures() {
        checkpoint.members.put("ds.csv", load("v2", 5));
        var failing = new PriorMemberResolver(new ReleaseStore(failingS3()), BUCKET, checkpoint);
        assertThrows(S3Exception.class, () -> failing.resolve("ds.csv", KEY, EntryAction.LOAD));
    }

    private S3Client failingS3() {
        S3Client s3 = spy(fake.client());
        doAnswer(
                invocation -> {
                    throw S3Exception.builder().statusCode(500).build();
                })
                .when(s3)
                .headObject(any(HeadObjectRequest.class));
        return s3;
    }

    private static final class StubCheckpoint implements MemberCheckpoint {
        final Map<String, Member> members = new HashMap<>();
        final Set<String> recovering = new HashSet<>();

        @Override
        public Member completed(String name) {
            return members.get(name);
        }

        @Override
        public boolean recovering(String name) {
            return recovering.contains(name);
        }

        @Override
        public void markRecovering(String name, Member member) throws IOException {
            recovering.add(name);
        }

        @Override
        public void save(String name, Member member) {
            members.put(name, member);
        }

        @Override
        public Set<String> names() {
            return members.keySet();
        }
    }
}
