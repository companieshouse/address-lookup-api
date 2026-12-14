package uk.gov.companieshouse.addresslookup.dbmigrate.fullload;

import static uk.gov.companieshouse.addresslookup.dbmigrate.fullload.FullLoadConfig.SOCKET_MARGIN_MILLIS;
import static uk.gov.companieshouse.addresslookup.dbmigrate.fullload.HaltReason.FULL_LOAD_DISABLED;
import static uk.gov.companieshouse.addresslookup.dbmigrate.fullload.HaltReason.IMPORT_INCOMPLETE;
import static uk.gov.companieshouse.addresslookup.dbmigrate.fullload.HaltReason.ROW_COUNT_MISMATCH;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongSupplier;
import software.amazon.awssdk.services.s3.S3Client;
import uk.gov.companieshouse.addresslookup.dbmigrate.connection.ConnectionFactory;
import uk.gov.companieshouse.addresslookup.dbmigrate.credentials.DbCredentialsSource;
import uk.gov.companieshouse.addresslookup.dbmigrate.fullload.UnitId.Check;
import uk.gov.companieshouse.addresslookup.dbmigrate.fullload.UnitId.ImportDataset;
import uk.gov.companieshouse.addresslookup.dbmigrate.fullload.UnitId.ImportUnit;
import uk.gov.companieshouse.addresslookup.dbmigrate.fullload.UnitId.IndexUnit;
import uk.gov.companieshouse.addresslookup.dbmigrate.fullload.UnitId.Prepare;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;

/**
 * Runs the manual FULL load one unit per invocation. What remains is worked out from the
 * database, so a lost or repeated invocation is harmless; the Supply Pipeline re-invokes until
 * the result is COMPLETE.
 *
 * <p>The import units are prepare, one import per dataset, then the completeness check. The index
 * units are one per index definition, then recording the release.
 */
public final class FullLoadService {
    /**
     * Every FULL invocation finishes inside 15 minutes, even though the Lambda timeout is longer to
     * leave room for schema migrations.
     */
    static final long MAX_RUN_MILLIS = Duration.ofMinutes(15).toMillis();

    private final FullLoadConfig config;
    private final Function<Duration, FullLoadDatabase> openDatabase;
    private final LandingScanGate scanGate;
    private final ImportUnitPlanner importUnits;
    private final FullLoadUnitRunner unitRunner;

    FullLoadService(FullLoadConfig config, LandingSource landing, Function<Duration, FullLoadDatabase> openDatabase) {
        this.config = config;
        this.openDatabase = openDatabase;
        this.scanGate = new LandingScanGate(landing, config.landingBucket());
        this.importUnits = new ImportUnitPlanner(config);
        this.unitRunner = new FullLoadUnitRunner(config);
    }

    /**
     * Reads the FULL load configuration from {@code environment} and connects with the database
     * credentials held in the {@code credentialsParameterPath} parameter.
     */
    public static FullLoadService create(
            Map<String, String> environment,
            S3Client s3,
            DbCredentialsSource credentialsSource,
            String credentialsParameterPath,
            ConnectionFactory connections) {
        return new FullLoadService(
                FullLoadConfig.fromEnv(environment),
                new S3LandingSource(s3),
                socketTimeout -> new JdbcFullLoadDatabase(
                        connections.open(credentialsSource.get(credentialsParameterPath), socketTimeout)));
    }

    public FullLoadOutcome handle(FullLoadRequest request, LongSupplier lambdaRemainingMillis) {
        long started = System.nanoTime();
        LongSupplier remainingMillis =
                () -> Math.min(
                        lambdaRemainingMillis.getAsLong(),
                        MAX_RUN_MILLIS - Duration.ofNanos(System.nanoTime() - started).toMillis());
        if (request.command().changesDatabase() && !config.allowFullLoad())
            return FullLoadOutcome.halted(
                    request,
                    null,
                    new FullLoadHalt(FULL_LOAD_DISABLED, "Set ALLOW_FULL_LOAD=true to enable the FULL load commands."),
                    started);
        // The socket timeout sits above every statement timeout (the run's end minus the statement margin).
        Duration socketTimeout =
                Duration.ofMillis(Math.max(SOCKET_MARGIN_MILLIS, remainingMillis.getAsLong() - SOCKET_MARGIN_MILLIS));
        try (FullLoadDatabase db = openDatabase.apply(socketTimeout)) {
            return switch (request.command()) {
                case FULL_STATUS -> status(request, db, started);
                case FULL_IMPORT -> importNext(request, db, remainingMillis, started);
                case FULL_BUILD_INDEXES -> indexNext(request, db, remainingMillis, started);
            };
        }
    }

    // ---- full-status ----

    private FullLoadOutcome status(FullLoadRequest request, FullLoadDatabase db, long started) {
        ImportState imports = importState(request, db);
        boolean checkPassed = imports.allDatasetsImported() && db.releaseComplete(imports.releaseId());
        // Until the import is complete, the indexes in the database may be left over from the previous FULL,
        // which each import drops one dataset at a time, so they say nothing about this release.
        IndexState indexes =
                checkPassed ? indexState(db, imports.releaseId()) : new IndexState(db.indexNames(), Set.of(), false);
        FullLoadProgress importProgress = checkPassed
                ? new FullLoadProgress(imports.counts().ran(), null)
                : new FullLoadProgress(imports.counts(), imports.next());
        FullLoadProgress indexProgress = new FullLoadProgress(indexes.counts(), indexes.next().orElse(null));
        return FullLoadOutcome.report(request, imports.releaseId(), importProgress, indexProgress, started);
    }

    // ---- full-import ----

    private FullLoadOutcome importNext(
            FullLoadRequest request, FullLoadDatabase db, LongSupplier remainingMillis, long started) {
        ImportState state = importState(request, db);
        ImportUnit unit = state.next();
        String manifestKey = KeyLayout.dataPackageManifestKey(request.landingVersion());

        Optional<FullLoadHalt> halt = importBlocker(request, db, state, unit, manifestKey)
                .or(() -> unitRunner.runInTime(unit, importUnits.plan(unit, request, state, manifestKey), db, remainingMillis));
        if (halt.isPresent())
            return FullLoadOutcome.halted(request, state.releaseId(), state.counts(), halt.get(), started);
        // The prepare unit has just created the release.
        String releaseId = state.releaseId() != null
                ? state.releaseId()
                : db.releaseId(request.dataPackage(), request.versionId()).orElse(null);
        return FullLoadOutcome.ran(request, releaseId, unit, state.counts(), started);
    }

    /** Why an import unit must not start: its dataset will not reconcile, or its Landing files are not ready. */
    private Optional<FullLoadHalt> importBlocker(
            FullLoadRequest request, FullLoadDatabase db, ImportState state, ImportUnit unit, String manifestKey) {
        KeyLayout.PackageVersion version = request.landingVersion();
        return switch (unit) {
            case Check _ -> Optional.empty();
            // A dataset selected again because its ledger row disagrees with the manifest would reload
            // the same CSV to the same rows, so stop and report instead of looping.
            case ImportDataset(String dataset) -> db.importProblem(state.releaseId(), dataset)
                    .map(problem -> new FullLoadHalt(ROW_COUNT_MISMATCH, problem))
                    .or(() -> scanGate.scan(
                            KeyLayout.versionPrefix(version),
                            manifestKey,
                            ImportUnitPlanner.csvKeyFor(unit, version).stream().toList()));
            case Prepare _ -> scanGate.scan(KeyLayout.versionPrefix(version), manifestKey, List.of());
        };
    }

    private ImportState importState(FullLoadRequest request, FullLoadDatabase db) {
        String releaseId = db.releaseId(request.dataPackage(), request.versionId()).orElse(null);
        List<String> datasets = db.datasets();
        Set<String> imported = releaseId == null ? Set.of() : db.importedDatasets(releaseId);
        return new ImportState(releaseId, datasets, imported);
    }

    // ---- full-build-indexes ----

    private FullLoadOutcome indexNext(
            FullLoadRequest request, FullLoadDatabase db, LongSupplier remainingMillis, long started) {
        String releaseId = importState(request, db).releaseId();
        if (releaseId == null || !db.releaseComplete(releaseId))
            return FullLoadOutcome.halted(
                    request,
                    releaseId,
                    new FullLoadHalt(IMPORT_INCOMPLETE, "Run full-import until it is COMPLETE first."),
                    started);
        IndexState state = indexState(db, releaseId);
        Optional<IndexUnit> next = state.next();
        if (next.isEmpty())
            return FullLoadOutcome.nothingLeft(request, releaseId, state.counts(), started);
        IndexUnit unit = next.get();
        return unitRunner.runInTime(unit, IndexState.callFor(unit, releaseId), db, remainingMillis)
                .map(halt -> FullLoadOutcome.halted(request, releaseId, state.counts(), halt, started))
                .orElseGet(() -> FullLoadOutcome.ran(request, releaseId, unit, state.counts(), started));
    }

    private IndexState indexState(FullLoadDatabase db, String releaseId) {
        if (releaseId == null)
            return new IndexState(db.indexNames(), Set.of(), false);
        return new IndexState(db.indexNames(), db.existingIndexNames(), db.releaseRecorded(releaseId));
    }
}
