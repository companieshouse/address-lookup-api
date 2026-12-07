package uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.required;

import java.io.IOException;
import java.util.Map;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.Member;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.MemberCheckpoint;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.ReleaseStore;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.StreamingS3;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/** Reconciles a ZIP member's checkpoint with the output already present in S3. */
final class PriorMemberResolver {
    private static final Logger LOG = LoggerFactory.getLogger(PriorMemberResolver.class.getName());

    /** What is already known about a member before (re)processing it. */
    record PriorMember(
            Member member, boolean recovering, boolean previouslyRecovering, boolean checkpointed) {}

    private final ReleaseStore store;
    private final String bucket;
    private final MemberCheckpoint checkpoint;

    PriorMemberResolver(ReleaseStore store, String bucket, MemberCheckpoint checkpoint) {
        this.store = store;
        this.bucket = bucket;
        this.checkpoint = checkpoint;
    }

    PriorMember resolve(String name, String outputKey, EntryAction action) throws IOException {
        Member previous = checkpoint.completed(name);
        boolean recovering = checkpoint.recovering(name);
        boolean previouslyRecovering = recovering;
        boolean checkpointed = previous != null && !recovering;
        if (previous == null && action != EntryAction.SKIP) {
            previous = previousOutput(outputKey, action);
        }
        if (previous == null)
            return new PriorMember(null, recovering, previouslyRecovering, checkpointed);
        validatePrior(previous, action, outputKey, name);
        if (action == EntryAction.SKIP) {
            return new PriorMember(previous, recovering, previouslyRecovering, checkpointed);
        }
        String currentVersion = currentOutputVersion(outputKey);
        if (currentVersion == null && !recovering) {
            LOG.error(
                    "FULL ZIP member output missing; restarting extraction",
                    Map.of("bucket", bucket, "key", outputKey, "member", name));
            checkpoint.markRecovering(name, previous);
            recovering = true;
            checkpointed = false;
        } else if (currentVersion != null && !currentVersion.equals(previous.versionId())) {
            check(recovering, "Completed ZIP member output changed: " + outputKey);
            Member current = previousOutput(outputKey, action);
            if (current != null && currentVersion.equals(current.versionId())) {
                check(
                        previous.bytes() == current.bytes() && previous.sha256().equals(current.sha256()),
                        "Recovered ZIP member output changed: " + outputKey);
                previous = current;
                recovering = false;
            }
        }
        return new PriorMember(previous, recovering, previouslyRecovering, checkpointed);
    }

    private static void validatePrior(
            Member previous, EntryAction action, String outputKey, String name) {
        check(
                previous.action().equals(action.name())
                        && previous.bytes() >= 0
                        && (action == EntryAction.SKIP
                                ? previous.outputKey() == null
                                        && previous.versionId() == null
                                        && previous.sha256() == null
                                : outputKey.equals(previous.outputKey())
                                        && previous.versionId() != null
                                        && previous.sha256() != null
                                        && previous.sha256().matches("[0-9a-f]{64}")),
                "Invalid FULL member checkpoint: " + name);
    }

    private String currentOutputVersion(String outputKey) {
        try {
            return store.version(bucket, outputKey);
        } catch (S3Exception failure) {
            if (failure.statusCode() != 404)
                throw failure;
            return null;
        }
    }

    private Member previousOutput(String outputKey, EntryAction action) throws IOException {
        var evidence = store.read(bucket, StreamingS3.checksumKey(outputKey));
        if (evidence == null)
            return null;
        var bytes = evidence.path("bytes");
        check(
                bucket.equals(required(evidence, "bucket"))
                        && outputKey.equals(required(evidence, "key"))
                        && bytes.isIntegralNumber()
                        && bytes.longValue() > 0,
                "Invalid existing output evidence: " + outputKey);
        return new Member(
                action.name(),
                bytes.longValue(),
                outputKey,
                required(evidence, "versionId"),
                required(evidence, "sha256"));
    }
}
