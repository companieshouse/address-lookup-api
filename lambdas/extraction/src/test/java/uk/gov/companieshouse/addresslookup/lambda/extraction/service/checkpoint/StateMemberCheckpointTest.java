package uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport;
import uk.gov.companieshouse.addresslookup.lambda.shared.testsupport.FakeS3;

final class StateMemberCheckpointTest {
    private static final String ZIP = "downloads/ds.zip";
    private static final String SHA = "a".repeat(64);
    private static final Member LOAD = new Member("LOAD", 5, "out/a.csv", "v1", SHA);
    private static final Member SKIP = new Member("SKIP", 3, null, null, null);

    private FakeS3 fake;
    private UnpackStateStore store;

    @BeforeEach
    void setUp() {
        fake = new FakeS3();
        store = new UnpackStateStore(fake.client(), "b", "state.json");
    }

    private StateMemberCheckpoint checkpoint(String zipJson) throws Exception {
        fake.objects.clear();
        var initial =
                (ObjectNode) RuntimeSupport.JSON.readTree("{\"files\":{\"" + ZIP + "\":" + zipJson + "}}");
        return new StateMemberCheckpoint(store, store.create(initial), ZIP);
    }

    @Test
    void startsEmpty() throws Exception {
        var checkpoint = checkpoint("{}");
        assertEquals(Set.of(), checkpoint.names());
        assertNull(checkpoint.completed("a.csv"));
        assertFalse(checkpoint.recovering("a.csv"));
    }

    @Test
    void savesAndReadsLoadAndSkipMembers() throws Exception {
        var checkpoint = checkpoint("{}");
        checkpoint.save("a.csv", LOAD);
        checkpoint.save("b.csv", SKIP);
        assertEquals(LOAD, checkpoint.completed("a.csv"));
        assertEquals(SKIP, checkpoint.completed("b.csv"));
        assertEquals(Set.of("a.csv", "b.csv"), checkpoint.names());
        assertTrue(store.read().value().path("files").path(ZIP).path("members").has("a.csv"));
    }

    @Test
    void rejectsDuplicateSave() throws Exception {
        var checkpoint = checkpoint("{}");
        checkpoint.save("a.csv", LOAD);
        assertThrows(IllegalArgumentException.class, () -> checkpoint.save("a.csv", LOAD));
    }

    @Test
    void recoveringMemberCanBeSavedAgain() throws Exception {
        var checkpoint = checkpoint("{}");
        checkpoint.markRecovering("a.csv", LOAD);
        assertTrue(checkpoint.recovering("a.csv"));
        assertEquals(LOAD, checkpoint.completed("a.csv"));
        assertThrows(IllegalArgumentException.class, () -> checkpoint.markRecovering("a.csv", LOAD));
        checkpoint.save("a.csv", LOAD);
        assertFalse(checkpoint.recovering("a.csv"));
        assertEquals(checkpoint.state(), store.read());
    }

    @Test
    void rejectsRecoveryOfSkippedMember() throws Exception {
        var checkpoint = checkpoint("{}");
        assertThrows(IllegalArgumentException.class, () -> checkpoint.markRecovering("a.csv", SKIP));
    }

    @Test
    void rejectsNonObjectMemberCollection() throws Exception {
        var checkpoint = checkpoint("{\"members\":[]}");
        assertThrows(IllegalArgumentException.class, () -> checkpoint.save("a.csv", SKIP));
    }

    @Test
    void rejectsMalformedStoredMembers() throws Exception {
        var notAnObject = checkpoint("{\"members\":{\"a\":\"text\"}}");
        var unknownStatus =
                checkpoint("{\"members\":{\"a\":{\"bytes\":1,\"status\":\"WAT\",\"action\":\"LOAD\"}}}");
        var skippedWithOutput =
                checkpoint(
                        "{\"members\":{\"a\":{\"bytes\":1,\"status\":\"COMPLETE\",\"action\":\"SKIP\","
                                + "\"outputKey\":\"k\"}}}");
        assertThrows(IllegalArgumentException.class, () -> notAnObject.completed("a"));
        assertThrows(IllegalArgumentException.class, () -> unknownStatus.completed("a"));
        assertThrows(IllegalArgumentException.class, () -> skippedWithOutput.completed("a"));
    }
}
