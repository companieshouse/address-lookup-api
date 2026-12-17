package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;

class FullLoadRequestTest {

    @Test
    void parsesTheCommandAndIds() {
        var request =
                FullLoadRequest.parse(
                        Map.of("command", "full-import", "dataPackage", "26094", "versionId", "158437"));

        assertEquals(new FullLoadRequest(FullLoadCommand.FULL_IMPORT, "26094", "158437"), request);
    }

    @Test
    void statusCanBeParsedWithoutIds() {
        var request = FullLoadRequest.parse(Map.of("command", "full-status"));

        assertEquals(new FullLoadRequest(FullLoadCommand.FULL_STATUS, null, null), request);
        assertFalse(request.hasIds());
    }

    @Test
    void aRequestWithIdsHasThem() {
        assertTrue(new FullLoadRequest(FullLoadCommand.FULL_STATUS, "26094", "158437").hasIds());
    }

    @ParameterizedTest
    @ValueSource(strings = {"full-status", "full-import", "full-build-indexes"})
    void oneIdWithoutTheOtherIsRejected(String command) {
        var onlyPackage = Map.<String, Object>of("command", command, "dataPackage", "26094");
        var onlyVersion = Map.<String, Object>of("command", command, "versionId", "158437");

        var first = assertThrows(MigrationException.class, () -> FullLoadRequest.parse(onlyPackage));
        var second = assertThrows(MigrationException.class, () -> FullLoadRequest.parse(onlyVersion));

        assertEquals(MigrationException.Code.INVALID_INPUT, first.code());
        assertTrue(first.getMessage().contains("must be given together"));
        assertEquals(MigrationException.Code.INVALID_INPUT, second.code());
        assertTrue(second.getMessage().contains("must be given together"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"full-import", "full-build-indexes"})
    void dataChangingCommandsWithoutIdsAreStillRejected(String command) {
        var event = Map.<String, Object>of("command", command);

        var failure = assertThrows(MigrationException.class, () -> FullLoadRequest.parse(event));

        assertEquals(MigrationException.Code.INVALID_INPUT, failure.code());
        assertTrue(failure.getMessage().contains("are required for " + command));
    }

    @Test
    void landingKeysAreAlwaysUnderTheMonthlyFullVersion() {
        var version = new FullLoadRequest(FullLoadCommand.FULL_STATUS, "26094", "158437").landingVersion();

        assertEquals("landing/monthly_full/26094/158437/", KeyLayout.versionPrefix(version));
    }

    @ParameterizedTest
    @ValueSource(strings = {"../monthly_full", "a/b", "landing/monthly_full/26094", "", " ", "a b",
            "26094a", "-1", "158_437", "123456789012345678901",
            "\u0662\u0666\u0660\u0669\u0664", "\uFF12\uFF16\uFF10\uFF19\uFF14"})
    void craftedIdsAreRejected(String id) {
        var event = Map.<String, Object>of("command", "full-import", "dataPackage", id, "versionId", "1");
        var other = Map.<String, Object>of("command", "full-import", "dataPackage", "1", "versionId", id);

        assertEquals(
                MigrationException.Code.INVALID_INPUT,
                assertThrows(MigrationException.class, () -> FullLoadRequest.parse(event)).code());
        assertEquals(
                MigrationException.Code.INVALID_INPUT,
                assertThrows(MigrationException.class, () -> FullLoadRequest.parse(other)).code());
    }

    @ParameterizedTest
    @ValueSource(strings = {"bucket", "prefix", "key", "feed", "sha256", "snapshotKey"})
    void theRequestCannotNameABucketPrefixOrKey(String field) {
        var event =
                Map.<String, Object>of(
                        "command", "full-import", "dataPackage", "1", "versionId", "2", field, "landing/monthly_full/1/2/");

        var failure = assertThrows(MigrationException.class, () -> FullLoadRequest.parse(event));

        assertTrue(failure.getMessage().contains("Unexpected field: " + field));
    }

    @Test
    void idsMustBeStrings() {
        var event = Map.<String, Object>of("command", "full-import", "dataPackage", 26094, "versionId", "2");

        assertThrows(MigrationException.class, () -> FullLoadRequest.parse(event));
    }

    @Test
    void onlyStatusLeavesTheDatabaseAlone() {
        assertFalse(FullLoadCommand.FULL_STATUS.changesDatabase());
        assertTrue(FullLoadCommand.FULL_IMPORT.changesDatabase());
        assertTrue(FullLoadCommand.FULL_BUILD_INDEXES.changesDatabase());
    }
}
