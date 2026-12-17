package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException;

class FullLoadServiceTest {

    private static final String BUCKET = "landing-bucket";
    private static final String PREFIX = "landing/monthly_full/26094/158437/";
    private static final String MANIFEST = PREFIX + "manifest/data_package_manifest.json";
    private static final List<String> DATASETS = List.of("add_gb_builtaddress", "add_isl_builtaddress");
    private static final List<String> INDEXES = List.of("a_pkey", "b_pkey", "a_idx", "b_idx");
    private static final String TARGET = "2026-12-01";
    private static final long FRESH_RUN_MILLIS = 900_000;

    private final FakeLanding landing = new FakeLanding();
    private final FakeDatabase db = new FakeDatabase();
    private long remainingMillis = FRESH_RUN_MILLIS;
    private final List<Duration> socketTimeouts = new ArrayList<>();

    private FullLoadService service(boolean allowFullLoad) {
        var config = new FullLoadConfig(BUCKET, "eu-west-2", allowFullLoad, 600_000, 30_000);
        return new FullLoadService(
                config,
                landing,
                socketTimeout -> {
                    socketTimeouts.add(socketTimeout);
                    return db;
                });
    }

    private Map<String, Object> invoke(FullLoadCommand command) {
        return service(true).handle(new FullLoadRequest(command, "26094", "158437"), () -> remainingMillis).toMap();
    }

    private void landEverything() {
        landing.keys.add(MANIFEST);
        for (String dataset : DATASETS)
            landing.keys.add(PREFIX + "downloads/" + dataset + ".csv");
        landing.keys.add(PREFIX + "downloads/add_gb_builtaddress/add_gb_builtaddress_altadd.csv");
        landing.keys.forEach(key -> landing.tags.put(key, LandingSource.CLEAN));
    }

    @Test
    void importRunsOneUnitPerInvocationUntilComplete() {
        landEverything();

        var prepare = invoke(FullLoadCommand.FULL_IMPORT);
        assertEquals("IN_PROGRESS", prepare.get("status"));
        assertEquals("prepare", prepare.get("unit"));
        assertEquals(1, prepare.get("unitsDone"));
        assertEquals(3, prepare.get("unitsRemaining"));
        assertEquals(
                Map.of("dataPackage", "26094", "versionId", "158437", "releaseId", "rel-1", "target", TARGET),
                prepare.get("release"));

        assertEquals("import:add_gb_builtaddress", invoke(FullLoadCommand.FULL_IMPORT).get("unit"));
        var last = invoke(FullLoadCommand.FULL_IMPORT);
        assertEquals("import:add_isl_builtaddress", last.get("unit"));
        assertEquals("IN_PROGRESS", last.get("status"));
        assertEquals(1, last.get("unitsRemaining"));
        var check = invoke(FullLoadCommand.FULL_IMPORT);
        assertEquals("check", check.get("unit"));
        assertEquals("COMPLETE", check.get("status"));
        assertEquals(0, check.get("unitsRemaining"));

        assertEquals(
                List.of(
                        "full_prepare(26094,158437,landing-bucket,eu-west-2," + MANIFEST + ")",
                        "full_import_dataset(rel-1,add_gb_builtaddress,landing-bucket,eu-west-2," + PREFIX
                                + "downloads/add_gb_builtaddress.csv)",
                        "full_import_dataset(rel-1,add_isl_builtaddress,landing-bucket,eu-west-2," + PREFIX
                                + "downloads/add_isl_builtaddress.csv)",
                        "full_check(rel-1)"),
                db.calls);
    }

    @Test
    void repeatingImportAfterCompleteLoadsNothingAgain() {
        landEverything();
        for (int i = 0; i < 4; i++)
            invoke(FullLoadCommand.FULL_IMPORT);
        db.calls.clear();

        var again = invoke(FullLoadCommand.FULL_IMPORT);

        assertEquals("COMPLETE", again.get("status"));
        assertEquals(List.of("full_check(rel-1)"), db.calls);
    }

    @Test
    void aKilledUnitIsRedoneBecauseNothingWasRecorded() {
        landEverything();
        invoke(FullLoadCommand.FULL_IMPORT);
        db.failNext("57014");

        var timedOut = invoke(FullLoadCommand.FULL_IMPORT);
        assertEquals("NEEDS_ATTENTION", timedOut.get("status"));
        assertEquals("UNIT_TIMEOUT", timedOut.get("reason"));

        assertEquals("import:add_gb_builtaddress", invoke(FullLoadCommand.FULL_IMPORT).get("unit"));
    }

    @Test
    void anUntaggedCsvReturnsInProgressAndImportsNothing() {
        landEverything();
        landing.tags.remove(PREFIX + "downloads/add_isl_builtaddress.csv");

        var result = invoke(FullLoadCommand.FULL_IMPORT);

        assertEquals("IN_PROGRESS", result.get("status"));
        assertEquals("SCAN_IN_PROGRESS", result.get("reason"));
        assertEquals(List.of(PREFIX + "downloads/add_isl_builtaddress.csv"), result.get("keys"));
        assertNull(result.get("unit"));
        assertTrue(db.calls.isEmpty());
    }

    @Test
    void aCsvNotTaggedCleanNeedsAttentionAndImportsNothing() {
        landEverything();
        landing.tags.put(PREFIX + "downloads/add_gb_builtaddress/add_gb_builtaddress_altadd.csv", "THREATS_FOUND");
        landing.tags.remove(PREFIX + "downloads/add_isl_builtaddress.csv");

        var result = invoke(FullLoadCommand.FULL_IMPORT);

        assertEquals("NEEDS_ATTENTION", result.get("status"));
        assertEquals("SCAN_NOT_CLEAN", result.get("reason"));
        assertEquals(List.of(PREFIX + "downloads/add_gb_builtaddress/add_gb_builtaddress_altadd.csv"), result.get("keys"));
        assertTrue(db.calls.isEmpty());
    }

    @Test
    void everyNotCleanKeyIsListedAndAnUntaggedOneDoesNotHideThem() {
        landing.keys.add(MANIFEST);
        landing.keys.add(PREFIX + "downloads/add_gb_builtaddress.csv");
        landing.keys.add(PREFIX + "downloads/add_isl_builtaddress.csv");
        landing.keys.add(PREFIX + "downloads/add_gb_royalmailaddress.csv");
        landing.keys.forEach(key -> landing.tags.put(key, "NO_THREATS_FOUND"));
        landing.tags.put(PREFIX + "downloads/add_gb_builtaddress.csv", "THREATS_FOUND");
        landing.tags.put(PREFIX + "downloads/add_isl_builtaddress.csv", "UNSUPPORTED");
        landing.tags.remove(PREFIX + "downloads/add_gb_royalmailaddress.csv");

        var result = invoke(FullLoadCommand.FULL_IMPORT);

        assertEquals("NEEDS_ATTENTION", result.get("status"));
        assertEquals("SCAN_NOT_CLEAN", result.get("reason"));
        assertEquals(
                List.of(
                        PREFIX + "downloads/add_gb_builtaddress.csv",
                        PREFIX + "downloads/add_isl_builtaddress.csv"),
                result.get("keys"));
        assertTrue(db.calls.isEmpty());
    }

    @Test
    void aTaggedManifestThatIsNotCleanBlocksPrepare() {
        landEverything();
        landing.tags.put(MANIFEST, "UNSUPPORTED");

        var result = invoke(FullLoadCommand.FULL_IMPORT);

        assertEquals("SCAN_NOT_CLEAN", result.get("reason"));
        assertTrue(db.calls.isEmpty());
    }

    @Test
    void aMissingManifestNeedsAttention() {
        var result = invoke(FullLoadCommand.FULL_IMPORT);

        assertEquals("MANIFEST_NOT_FOUND", result.get("reason"));
        assertTrue(db.calls.isEmpty());
    }

    @Test
    void onlyKeysUnderTheRequestedVersionPrefixAreListed() {
        landEverything();

        invoke(FullLoadCommand.FULL_IMPORT);

        assertEquals(List.of(PREFIX), landing.listedPrefixes);
    }

    @Test
    void aUnitDoesNotStartWithoutEnoughTimeLeft() {
        landEverything();
        remainingMillis = 600_000;

        var result = invoke(FullLoadCommand.FULL_IMPORT);

        assertEquals("IN_PROGRESS", result.get("status"));
        assertEquals("INSUFFICIENT_TIME", result.get("reason"));
        assertTrue(db.calls.isEmpty());
    }

    @Test
    void theStatementTimeoutStaysBelowTheRemainingTimeAndTheSocketTimeoutAboveIt() {
        landEverything();

        invoke(FullLoadCommand.FULL_IMPORT);

        long statementTimeout = db.statementTimeouts.getFirst().toMillis();
        assertTrue(statementTimeout > 860_000 && statementTimeout <= 870_000, "statement timeout " + statementTimeout);
        assertTrue(socketTimeouts.getFirst().compareTo(db.statementTimeouts.getFirst()) > 0);
        assertTrue(socketTimeouts.getFirst().toMillis() < FRESH_RUN_MILLIS);
    }

    @Test
    void aLongerLambdaTimeoutStillKeepsTheUnitInsideFifteenMinutes() {
        landEverything();
        remainingMillis = 1_800_000;

        invoke(FullLoadCommand.FULL_IMPORT);

        assertTrue(db.statementTimeouts.getFirst().toMillis() <= 870_000);
        assertTrue(socketTimeouts.getFirst().toMillis() < FullLoadService.MAX_RUN_MILLIS);
    }

    @Test
    void completenessFailureNeedsAttention() {
        landEverything();
        db.prepared = true;
        db.imported.addAll(DATASETS);
        db.failNext("AL001");

        var result = invoke(FullLoadCommand.FULL_IMPORT);

        assertEquals("COMPLETENESS_FAILED", result.get("reason"));
    }

    @Test
    void aDatasetWhoseLedgerRowDisagreesWithTheManifestHaltsInsteadOfReloading() {
        landEverything();
        db.prepared = true;
        // Only the matching dataset counts as imported; the other has a ledger row that disagrees.
        db.imported.add(DATASETS.get(1));
        db.problems.put(
                DATASETS.get(0), "add_gb_builtaddress: ROW_COUNT_MISMATCH (expected 20, loaded 19)");

        var result = invoke(FullLoadCommand.FULL_IMPORT);

        assertEquals("NEEDS_ATTENTION", result.get("status"));
        assertEquals("ROW_COUNT_MISMATCH", result.get("reason"));
        assertEquals("add_gb_builtaddress: ROW_COUNT_MISMATCH (expected 20, loaded 19)", result.get("detail"));
        assertTrue(db.calls.isEmpty(), "the table must not be reloaded for the same CSV");

        // Re-invoking halts the same way rather than reloading on every call.
        var again = invoke(FullLoadCommand.FULL_IMPORT);
        assertEquals("ROW_COUNT_MISMATCH", again.get("reason"));
        assertTrue(db.calls.isEmpty());
    }

    @Test
    void aLockedReleaseReturnsInProgressSoThePipelineRetries() {
        landEverything();
        db.failNext("AL002");

        var locked = invoke(FullLoadCommand.FULL_IMPORT);

        assertEquals("IN_PROGRESS", locked.get("status"));
        assertEquals("RELEASE_LOCKED", locked.get("reason"));
        assertEquals("prepare", invoke(FullLoadCommand.FULL_IMPORT).get("unit"));
    }

    @Test
    void aRejectedReleaseNeedsAttentionInsteadOfFailingTheInvocation() {
        landEverything();
        db.failNext("AL003");

        var result = invoke(FullLoadCommand.FULL_IMPORT);

        assertEquals("NEEDS_ATTENTION", result.get("status"));
        assertEquals("RELEASE_REJECTED", result.get("reason"));
    }

    @Test
    void anUnexpectedUnitFailureFailsTheInvocation() {
        landEverything();
        db.failNext("XX000");

        var failure = assertThrows(MigrationException.class, () -> invoke(FullLoadCommand.FULL_IMPORT));

        assertEquals(MigrationException.Code.FULL_LOAD_FAILED, failure.code());
    }

    @Test
    void indexesWaitForACompleteImport() {
        var result = invoke(FullLoadCommand.FULL_BUILD_INDEXES);

        assertEquals("NEEDS_ATTENTION", result.get("status"));
        assertEquals("IMPORT_INCOMPLETE", result.get("reason"));
        assertTrue(db.calls.isEmpty());
    }

    @Test
    void indexesRunOneUnitPerInvocationThenRecordTheRelease() {
        db.completeImport();

        List<Object> statuses = new ArrayList<>();
        List<Object> units = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            var result = invoke(FullLoadCommand.FULL_BUILD_INDEXES);
            statuses.add(result.get("status"));
            units.add(result.get("unit"));
        }

        assertEquals(
                List.of("IN_PROGRESS", "IN_PROGRESS", "IN_PROGRESS", "IN_PROGRESS", "COMPLETE", "COMPLETE"),
                statuses);
        assertEquals(
                java.util.Arrays.asList("index:a_pkey", "index:b_pkey", "index:a_idx", "index:b_idx", "record-release", null),
                units);
        assertEquals(
                List.of(
                        "full_build_index(rel-1,a_pkey)",
                        "full_build_index(rel-1,b_pkey)",
                        "full_build_index(rel-1,a_idx)",
                        "full_build_index(rel-1,b_idx)",
                        "full_record_release(rel-1)"),
                db.calls);
    }

    @Test
    void aDuplicateKeyNeedsAttention() {
        db.completeImport();
        db.failNext("23505");

        var result = invoke(FullLoadCommand.FULL_BUILD_INDEXES);

        assertEquals("DUPLICATE_KEY", result.get("reason"));
    }

    @Test
    void dataChangingCommandsRefuseWhenFullLoadIsNotAllowed() {
        landEverything();
        var service = service(false);

        for (FullLoadCommand command : List.of(FullLoadCommand.FULL_IMPORT, FullLoadCommand.FULL_BUILD_INDEXES)) {
            var result = service.handle(new FullLoadRequest(command, "26094", "158437"), () -> remainingMillis).toMap();
            assertEquals("NEEDS_ATTENTION", result.get("status"));
            assertEquals("FULL_LOAD_DISABLED", result.get("reason"));
        }
        assertTrue(db.calls.isEmpty());
        assertTrue(socketTimeouts.isEmpty());
    }

    @Test
    void statusStillWorksWhenFullLoadIsNotAllowedAndChangesNothing() {
        db.prepared = true;
        db.imported.add("add_gb_builtaddress");

        var request = new FullLoadRequest(FullLoadCommand.FULL_STATUS, "26094", "158437");
        var result = service(false).handle(request, () -> remainingMillis).toMap();

        assertEquals("IN_PROGRESS", result.get("status"));
        assertEquals("import:add_isl_builtaddress", result.get("unit"));
        assertEquals(2, result.get("unitsDone"));
        assertEquals(Map.of("unitsDone", 2, "unitsRemaining", 2, "next", "import:add_isl_builtaddress"), result.get("import"));
        assertEquals(Map.of("unitsDone", 0, "unitsRemaining", 5, "next", "index:a_pkey"), result.get("indexes"));
        assertTrue(db.calls.isEmpty());
        assertTrue(landing.listedPrefixes.isEmpty());
    }

    @Test
    void statusIsCompleteOnceImportedAndIndexed() {
        db.completeImport();
        db.indexes.addAll(INDEXES);
        db.recorded = true;

        var result = invoke(FullLoadCommand.FULL_STATUS);

        assertEquals("COMPLETE", result.get("status"));
        assertNull(result.get("unit"));
        assertEquals(0, result.get("unitsRemaining"));
    }

    @Test
    void statusDoesNotCountIndexesLeftOverFromThePreviousLoadAsDone() {
        db.prepared = true;
        db.indexes.addAll(INDEXES);
        db.recorded = true;

        db.imported.add("add_gb_builtaddress");
        var partial = invoke(FullLoadCommand.FULL_STATUS);

        assertEquals("import:add_isl_builtaddress", partial.get("unit"));
        assertEquals(Map.of("unitsDone", 0, "unitsRemaining", 5, "next", "index:a_pkey"), partial.get("indexes"));
        assertEquals(2, partial.get("unitsDone"));

        db.imported.add("add_isl_builtaddress");
        var imported = invoke(FullLoadCommand.FULL_STATUS);

        assertEquals("COMPLETE", imported.get("status"));
        assertEquals(0, imported.get("unitsRemaining"));
        assertEquals(5, ((Map<?, ?>) imported.get("indexes")).get("unitsDone"));
    }

    @Test
    void configRejectsAStatementMarginTooSmallForTheSocketMargin() {
        var tooSmall = assertThrows(
                IllegalStateException.class,
                () -> new FullLoadConfig(BUCKET, "eu-west-2", true, 600_000, 10_999));

        assertEquals("FULL_STATEMENT_MARGIN_SECONDS must be at least 11", tooSmall.getMessage());
        assertEquals(11_000, new FullLoadConfig(BUCKET, "eu-west-2", true, 600_000, 11_000).statementMarginMillis());
    }

    @Test
    void statusBeforeAnythingIsLoadedIsInProgressWithEveryUnitRemaining() {
        var result = invoke(FullLoadCommand.FULL_STATUS);

        assertEquals("IN_PROGRESS", result.get("status"));
        assertEquals("prepare", result.get("unit"));
        assertEquals(0, result.get("unitsDone"));
        assertEquals(9, result.get("unitsRemaining"));
        assertFalse(result.containsKey("keys"));
    }

    private Map<String, Object> invokeStatusWithoutIds() {
        return service(true)
                .handle(new FullLoadRequest(FullLoadCommand.FULL_STATUS, null, null), () -> remainingMillis)
                .toMap();
    }

    @Test
    void statusWithoutIdsAfterACompleteFullReportsThatFullAsComplete() {
        db.completeImport();
        db.indexes.addAll(INDEXES);
        db.recorded = true;
        db.fulls.add(new FullLoadRelease("rel-1", "26094", "158437", TARGET));

        var result = invokeStatusWithoutIds();

        assertEquals("COMPLETE", result.get("status"));
        assertEquals(
                Map.of("dataPackage", "26094", "versionId", "158437", "releaseId", "rel-1", "target", TARGET),
                result.get("release"));
        assertEquals(0, result.get("unitsRemaining"));
    }

    @Test
    void statusWithoutIdsWhileTheLatestFullIsPartLoadedReturnsInProgressWithItsProgress() {
        db.prepared = true;
        db.imported.add(DATASETS.get(0));
        db.fulls.add(new FullLoadRelease("rel-1", "26094", "158437", TARGET));

        var result = invokeStatusWithoutIds();

        assertEquals("IN_PROGRESS", result.get("status"));
        assertEquals("import:add_isl_builtaddress", result.get("unit"));
        assertEquals(
                Map.of("dataPackage", "26094", "versionId", "158437", "releaseId", "rel-1", "target", TARGET),
                result.get("release"));
        assertEquals(
                Map.of("unitsDone", 2, "unitsRemaining", 2, "next", "import:add_isl_builtaddress"),
                result.get("import"));
    }

    @Test
    void statusWithoutIdsWhenNoFullIsRecordedNeedsAttention() {
        var result = invokeStatusWithoutIds();

        assertEquals("NEEDS_ATTENTION", result.get("status"));
        assertEquals("NO_FULL_LOADED", result.get("reason"));
        assertTrue(db.calls.isEmpty());
    }

    @Test
    void statusWithoutIdsReportsTheLaterOfTwoFulls() {
        db.fulls.add(new FullLoadRelease("rel-1", "26094", "158437", "2026-11-01"));
        db.fulls.add(new FullLoadRelease("rel-2", "26121", "159002", TARGET));

        var result = invokeStatusWithoutIds();

        assertEquals(
                Map.of("dataPackage", "26121", "versionId", "159002", "releaseId", "rel-2", "target", TARGET),
                result.get("release"));
        assertEquals("IN_PROGRESS", result.get("status"));
    }

    @Test
    void statusWithoutIdsIsAllowedEvenWhenFullLoadIsNotAllowed() {
        db.completeImport();
        db.indexes.addAll(INDEXES);
        db.recorded = true;
        db.fulls.add(new FullLoadRelease("rel-1", "26094", "158437", TARGET));

        var result = service(false)
                .handle(new FullLoadRequest(FullLoadCommand.FULL_STATUS, null, null), () -> remainingMillis)
                .toMap();

        assertEquals("COMPLETE", result.get("status"));
        assertTrue(db.calls.isEmpty());
    }

    private static final class FakeLanding implements LandingSource {
        final Set<String> keys = new LinkedHashSet<>();
        final Map<String, String> tags = new HashMap<>();
        final List<String> listedPrefixes = new ArrayList<>();

        @Override
        public List<String> listKeys(String bucket, String prefix) {
            listedPrefixes.add(prefix);
            return keys.stream().filter(k -> k.startsWith(prefix)).toList();
        }

        @Override
        public Optional<String> scanStatus(String bucket, String key) {
            return Optional.ofNullable(tags.get(key));
        }
    }

    /** Applies each unit's effect the way the procedures record it. */
    private static final class FakeDatabase implements FullLoadDatabase {
        final List<String> calls = new ArrayList<>();
        final List<Duration> statementTimeouts = new ArrayList<>();
        final Set<String> imported = new LinkedHashSet<>();
        final Set<String> indexes = new LinkedHashSet<>();
        /** Datasets whose ledger row disagrees with the manifest, mapped to the problem detail. */
        final Map<String, String> problems = new HashMap<>();
        /** The FULL releases recorded in release_history, as the latest-FULL lookup would find them. */
        final List<FullLoadRelease> fulls = new ArrayList<>();
        boolean prepared;
        boolean recorded;
        private String failWith;

        void failNext(String sqlState) {
            this.failWith = sqlState;
        }

        void completeImport() {
            prepared = true;
            imported.addAll(DATASETS);
        }

        @Override
        public Optional<FullLoadRelease> release(String dataPackage, String versionId) {
            return prepared
                    ? Optional.of(new FullLoadRelease("rel-1", dataPackage, versionId, TARGET))
                    : Optional.empty();
        }

        @Override
        public Optional<FullLoadRelease> latestFull() {
            return fulls.stream().max(Comparator.comparing(FullLoadRelease::target));
        }

        @Override
        public List<String> datasets() {
            return DATASETS;
        }

        @Override
        public Set<String> importedDatasets(String releaseId) {
            return Set.copyOf(imported);
        }

        @Override
        public Optional<String> importProblem(String releaseId, String dataset) {
            return Optional.ofNullable(problems.get(dataset));
        }

        @Override
        public boolean releaseComplete(String releaseId) {
            return imported.containsAll(DATASETS);
        }

        @Override
        public List<String> indexNames() {
            return INDEXES;
        }

        @Override
        public Set<String> existingIndexNames() {
            return Set.copyOf(indexes);
        }

        @Override
        public boolean releaseRecorded(String releaseId) {
            return recorded;
        }

        @Override
        public void run(Unit unit, Duration statementTimeout) {
            statementTimeouts.add(statementTimeout);
            if (failWith != null) {
                String sqlState = failWith;
                failWith = null;
                throw new UnitFailedException(sqlState, "unit failed", null);
            }
            calls.add(unit.procedure() + "(" + String.join(",", unit.arguments()) + ")");
            List<String> args = unit.arguments();
            switch (unit.procedure()) {
                case "full_prepare" -> prepared = true;
                case "full_import_dataset" -> imported.add(args.get(1));
                case "full_build_index" -> indexes.add(args.get(1));
                case "full_record_release" -> recorded = true;
                default -> {
                    // Other procedures have no state to track in this fake.
                }
            }
        }

        @Override
        public void close() {
            // Nothing to release: the fake holds no connection.
        }
    }
}
