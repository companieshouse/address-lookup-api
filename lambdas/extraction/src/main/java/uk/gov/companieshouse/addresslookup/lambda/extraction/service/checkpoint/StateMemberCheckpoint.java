package uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint;

import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.ACTION;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.BYTES;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.FILES;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.MEMBERS;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.OUTPUT_KEY;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.SHA256;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.STATUS;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.VERSION_ID;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.required;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.UnpackStateStore.State;

/** Records ZIP member progress inside the unpack state document of one ZIP file. */
public final class StateMemberCheckpoint implements MemberCheckpoint {
    private static final String MEMBER_COMPLETE = "COMPLETE";
    private static final String MEMBER_RECOVERING = "RECOVERING";
    private static final String MEMBER_SKIP = "SKIP";

    private final UnpackStateStore store;
    private final String zipKey;
    private State state;

    public StateMemberCheckpoint(UnpackStateStore store, State state, String zipKey) {
        this.store = store;
        this.state = state;
        this.zipKey = zipKey;
    }

    public State state() {
        return state;
    }

    private JsonNode members() {
        return state.value().path(FILES).path(zipKey).path(MEMBERS);
    }

    @Override
    public Set<String> names() {
        return members().isMissingNode()
                ? Set.of()
                : members().properties().stream().map(Map.Entry::getKey).collect(Collectors.toSet());
    }

    @Override
    public Member completed(String name) {
        JsonNode member = members().path(name);
        if (member.isMissingNode())
            return null;
        check(
                member.isObject() && member.path(BYTES).isIntegralNumber(),
                "Invalid FULL member checkpoint: " + name);
        check(
                MEMBER_COMPLETE.equals(required(member, STATUS))
                        || MEMBER_RECOVERING.equals(required(member, STATUS)),
                "Invalid FULL member status: " + name);
        String action = required(member, ACTION);
        boolean skipped = MEMBER_SKIP.equals(action);
        if (skipped) {
            check(
                    !member.has(OUTPUT_KEY) && !member.has(VERSION_ID) && !member.has(SHA256),
                    "Invalid skipped FULL member checkpoint: " + name);
        }
        return new Member(
                action,
                member.path(BYTES).longValue(),
                skipped ? null : required(member, OUTPUT_KEY),
                skipped ? null : required(member, VERSION_ID),
                skipped ? null : required(member, SHA256));
    }

    @Override
    public boolean recovering(String name) {
        return MEMBER_RECOVERING.equals(members().path(name).path(STATUS).asText());
    }

    @Override
    public void markRecovering(String name, Member member) throws IOException {
        check(member.outputKey() != null && !recovering(name), "Invalid FULL member recovery: " + name);
        ObjectNode zip = (ObjectNode) state.value().path(FILES).path(zipKey);
        ObjectNode checkpoints =
                zip.path(MEMBERS).isMissingNode() ? zip.putObject(MEMBERS) : (ObjectNode) zip.path(MEMBERS);
        checkpoints
                .putObject(name)
                .put(STATUS, MEMBER_RECOVERING)
                .put(ACTION, member.action())
                .put(BYTES, member.bytes())
                .put(OUTPUT_KEY, member.outputKey())
                .put(VERSION_ID, member.versionId())
                .put(SHA256, member.sha256());
        state = store.save(state);
    }

    @Override
    public void save(String name, Member member) throws IOException {
        ObjectNode zip = (ObjectNode) state.value().path(FILES).path(zipKey);
        ObjectNode checkpoints;
        if (zip.path(MEMBERS).isMissingNode()) {
            checkpoints = zip.putObject(MEMBERS);
        } else {
            check(zip.path(MEMBERS).isObject(), "Invalid FULL member checkpoints");
            checkpoints = (ObjectNode) zip.path(MEMBERS);
        }
        check(!checkpoints.has(name) || recovering(name), "Duplicate FULL member checkpoint: " + name);
        var recorded =
                checkpoints
                        .putObject(name)
                        .put(STATUS, MEMBER_COMPLETE)
                        .put(ACTION, member.action())
                        .put(BYTES, member.bytes());
        if (member.outputKey() != null) {
            recorded
                    .put(OUTPUT_KEY, member.outputKey())
                    .put(VERSION_ID, member.versionId())
                    .put(SHA256, member.sha256());
        }
        state = store.save(state);
    }
}
