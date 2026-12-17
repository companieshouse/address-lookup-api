package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * What the FULL load reads from the database to work out the next unit, and the one write: running
 * a unit. Nothing is remembered between invocations except what the database holds.
 */
public interface FullLoadDatabase extends AutoCloseable {

    /** One {@code os_ingest} procedure call, run as one unit. */
    record Unit(String procedure, List<String> arguments) {}

    /** A unit that failed and was rolled back. */
    final class UnitFailedException extends RuntimeException {
        private final String sqlState;

        public UnitFailedException(String sqlState, String message, Throwable cause) {
            super(message, cause);
            this.sqlState = sqlState;
        }

        public String sqlState() {
            return sqlState;
        }
    }

    /** The release recorded for the FULL manifest of this package and version, if prepared. */
    Optional<FullLoadRelease> release(String dataPackage, String versionId);

    /**
     * The latest FULL prepared, part-loaded or recorded, read from its manifest row. Empty until the
     * first FULL has been prepared, which is what full-status without IDs reports as
     * {@code NO_FULL_LOADED}.
     */
    Optional<FullLoadRelease> latestFull();

    /** The enabled datasets in import order. */
    List<String> datasets();

    /**
     * The datasets whose ledger row for the release matches the manifest, i.e. those the completeness
     * check reports as OK. A ledger row that disagrees with the manifest is not included, so the
     * dataset is selected again and {@link #importProblem} can explain why.
     */
    Set<String> importedDatasets(String releaseId);

    /**
     * The completeness problem of one dataset that already has a ledger row for the release, empty
     * when it has no row or its row matches the manifest. Reloading the same CSV would produce the
     * same rows, so the caller halts instead of importing again.
     */
    Optional<String> importProblem(String releaseId, String dataset);

    boolean releaseComplete(String releaseId);

    /** Every index definition name, primary keys first. */
    List<String> indexNames();

    /** The keys and indexes that exist on the active tables. */
    Set<String> existingIndexNames();

    boolean releaseRecorded(String releaseId);

    /**
     * Runs the unit in one transaction holding the release lock, with {@code statement_timeout} set
     * so the database cancels and rolls back an overrunning unit.
     *
     * @throws UnitFailedException when the unit fails; nothing it did is kept
     */
    void run(Unit unit, Duration statementTimeout);

    @Override
    void close();
}
