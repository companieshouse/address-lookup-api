package uk.gov.companieshouse.addresslookup.lambda.upload.apply;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.CollapsedRow;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.CouRejectedException;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.DatasetLoad;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.Operation;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.CouRelease;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.Preconditions;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.ReleaseJournal;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;
import uk.gov.companieshouse.release.model.Dataset;

/**
 * Applies one COU to the six active tables in a single JDBC transaction under the transaction-level
 * advisory lock {@code os_ingest.release_lock_key()}: the staging manifest (expected rows from the OS
 * manifest's recordCount) and ledger rows (rows read from each CSV), the completeness check, the
 * deletes and upserts per dataset, the row counts and the release_history row. The lock is tried,
 * never waited for, as the FULL load units do. Any exception rolls back, and the next run restarts
 * the release.
 *
 * <p>The caller owns the connection; this class commits or rolls back the transaction it opens and
 * restores the connection's auto-commit mode. Not thread-safe.
 */
public final class CouApplier {
    private static final Logger LOG = LoggerFactory.getLogger(CouApplier.class.getName());
    private static final String DATASET_FIELD = "dataset";
    private static final String TABLE_FIELD = "table";

    /**
     * Longest any one statement may run. A Lambda that times out leaves its session behind; this and
     * the idle limit make the server end that session and release the lock instead of holding it.
     */
    static final String STATEMENT_TIMEOUT = "5min";

    /** Longest the transaction may sit idle between statements, for the same orphaned-session reason. */
    static final String IDLE_IN_TRANSACTION_TIMEOUT = "60s";

    /** What one apply attempt ended as. A rejected release throws {@link CouRejectedException}. */
    public enum Outcome {
        /** The release is committed and recorded in release_history. */
        APPLIED,
        /** The chain moved since the release was selected, or it is already applied: nothing changed. */
        STALE,
        /**
         * Another apply or a FULL load unit holds the release lock, or a FULL load is in progress
         * between its units: nothing changed.
         */
        BUSY
    }

    private final Connection connection;
    private final int batchSize;
    private final Map<Dataset, TableSchema> schemas = new EnumMap<>(Dataset.class);

    /** @param batchSize rows per upsert statement, capped by {@link TableWriter} */
    public CouApplier(Connection connection, int batchSize) {
        this.connection = Objects.requireNonNull(connection, "connection");
        if (batchSize <= 0)
            throw new IllegalArgumentException("Batch size must be positive");
        this.batchSize = batchSize;
    }

    /**
     * @param previousReleaseId the last applied release, recorded as this release's {@code previous}
     * @param expectedLastTarget the last applied target the release was selected against
     * @throws CouRejectedException when the completeness check fails, the release holds values the
     *     tables refuse, or a precondition fails under the lock; the transaction is rolled back
     */
    public Outcome apply(
            CouRelease cou,
            List<DatasetLoad> loads,
            String previousReleaseId,
            LocalDate expectedLastTarget)
            throws SQLException, CouRejectedException {
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        Outcome outcome;
        try {
            outcome = applyInTransaction(cou, loads, previousReleaseId, expectedLastTarget);
        } catch (SQLException | RuntimeException | CouRejectedException e) {
            rollbackAfter(e);
            restoreAutoCommitAfter(autoCommit, e);
            throw e;
        }
        connection.setAutoCommit(autoCommit);
        return outcome;
    }

    private Outcome applyInTransaction(
            CouRelease cou, List<DatasetLoad> loads, String previousReleaseId, LocalDate expectedLastTarget)
            throws SQLException, CouRejectedException {
        limitTransaction();
        // A FULL load commits unit by unit, so between its units the lock is free but the tables are its.
        if (!tryReleaseLock() || Preconditions.fullLoadInProgress(connection)) {
            connection.rollback();
            return Outcome.BUSY;
        }
        if (!chainUnchanged(cou, previousReleaseId, expectedLastTarget)) {
            connection.rollback();
            return Outcome.STALE;
        }

        // Checked again under the lock: the caller's check ran before it, so a FULL could have intervened.
        Optional<ReasonCode> blocked = Preconditions.check(connection);
        if (blocked.isPresent()) {
            throw new CouRejectedException(blocked.get(), null, "precondition failed under the release lock");
        }

        recordManifestAndLedger(cou, loads, previousReleaseId);
        requireComplete(cou);
        var netChange = new EnumMap<Dataset, Long>(Dataset.class);
        for (DatasetLoad load : loads)
            netChange.merge(load.dataset(), applyDataset(load, cou.releaseId()), Long::sum);
        recordHistory(cou, previousReleaseId, netChange);
        connection.commit();
        return Outcome.APPLIED;
    }

    /** Keeps the original failure primary: a failed rollback is attached to it, not thrown instead. */
    private void rollbackAfter(Exception failure) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    private void restoreAutoCommitAfter(boolean autoCommit, Exception failure) {
        try {
            connection.setAutoCommit(autoCommit);
        } catch (SQLException restoreFailure) {
            failure.addSuppressed(restoreFailure);
        }
    }

    private void limitTransaction() throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "SELECT set_config('statement_timeout', ?, true),"
                                + " set_config('idle_in_transaction_session_timeout', ?, true)")) {
            statement.setString(1, STATEMENT_TIMEOUT);
            statement.setString(2, IDLE_IN_TRANSACTION_TIMEOUT);
            statement.execute();
        }
    }

    private boolean tryReleaseLock() throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement("SELECT pg_try_advisory_xact_lock(os_ingest.release_lock_key())");
                ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getBoolean(1);
        }
    }

    /**
     * Under the lock: the tail of release_history must still be the release this one was selected
     * against. An applied release has itself as the tail, so a re-run is stale too. The release's
     * target must also be after the last applied one, so an earlier or equal target is never applied.
     */
    private boolean chainUnchanged(CouRelease cou, String previousReleaseId, LocalDate expectedLastTarget)
            throws SQLException {
        ReleaseJournal.State tail = ReleaseJournal.read(connection);
        LocalDate latest = tail.lastAppliedTarget();
        return Objects.equals(expectedLastTarget, latest)
                && Objects.equals(previousReleaseId, tail.lastAppliedReleaseId())
                && (latest == null || cou.manifest().target().isAfter(latest));
    }

    /** What the OS manifest expects for one dataset: its main file and row count. */
    private record ExpectedEntry(String dataset, String file, long rows) {}

    /**
     * The manifest expects every dataset with the OS recordCount, as the FULL load does; the ledger
     * records what was read. The completeness check then compares two independent sources.
     */
    private void recordManifestAndLedger(CouRelease cou, List<DatasetLoad> loads, String previousReleaseId)
            throws SQLException {
        var expectedEntries = new ArrayList<ExpectedEntry>();
        for (Dataset dataset : Dataset.values()) {
            expectedEntries.add(
                    new ExpectedEntry(
                            dataset.datasetName(),
                            DatasetLoad.mainFileName(dataset),
                            cou.manifest().summaries().get(dataset).recordCount()));
        }
        ArrayNode expected = RuntimeSupport.JSON.valueToTree(expectedEntries);
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "INSERT INTO os_stage.data_package_manifest"
                                + " (release_id, mode, target, previous, package_id, version_id, datasets)"
                                + " VALUES (?, 'COU', ?, ?, ?, ?, ?::jsonb)")) {
            statement.setString(1, cou.releaseId());
            statement.setString(2, cou.manifest().target().toString());
            statement.setString(3, previousReleaseId);
            statement.setString(4, cou.version().packageId());
            statement.setString(5, cou.version().versionId());
            statement.setString(6, expected.toString());
            statement.executeUpdate();
        }
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "INSERT INTO os_stage.import_ledger (release_id, dataset, file, rows)"
                                + " VALUES (?, ?, ?, ?)")) {
            for (DatasetLoad load : loads) {
                statement.setString(1, cou.releaseId());
                statement.setString(2, load.dataset().datasetName());
                statement.setString(3, load.fileName());
                statement.setLong(4, load.rawRows());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    /**
     * An incomplete release is a bad COU: the pinned CSV and manifest will not change on retry, so it
     * rolls back and needs an operator. The message names datasets, files and counts, never values.
     */
    private void requireComplete(CouRelease cou) throws SQLException, CouRejectedException {
        var problems = new ArrayList<String>();
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "SELECT dataset, file, expected_rows, loaded_rows, status"
                                + " FROM os_ingest.check_release_completeness(?) WHERE status <> 'OK'")) {
            statement.setString(1, cou.releaseId());
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next())
                    problems.add(
                            rows.getString(DATASET_FIELD) + "/" + rows.getString("file") + "="
                                    + rows.getString("status") + " (expected " + rows.getString("expected_rows")
                                    + ", loaded " + rows.getString("loaded_rows") + ")");
            }
        }
        if (!problems.isEmpty())
            throw new CouRejectedException(
                    ReasonCode.INVALID_COU, null, "release incomplete: " + String.join(", ", problems));
    }

    /** @return the change in the table's row count: rows inserted less rows deleted */
    private long applyDataset(DatasetLoad load, String releaseId) throws SQLException, CouRejectedException {
        TableSchema schema = schema(load.dataset());
        var deletes = new ArrayList<Long>();
        var upserts = new ArrayList<Map.Entry<Long, CollapsedRow>>();
        load.collapsed()
                .forEach(
                        (key, row) -> {
                            if (row.operation() == Operation.DELETE)
                                deletes.add(key);
                            else
                                upserts.add(Map.entry(key, row));
                        });

        var writer = new TableWriter(connection, schema, batchSize);
        long deleted = writer.delete(deletes);
        if (deleted != deletes.size())
            warn(schema, "DELETE found fewer keys than the COU listed",
                    "expected", deletes.size(), "deleted", deleted);
        TableWriter.UpsertCounts upserted = writer.upsert(upserts, releaseId);
        if (upserted.newAlreadyPresent() > 0)
            warn(schema, "New COU rows already existed in the active table",
                    "count", upserted.newAlreadyPresent());
        return upserted.inserted() - deleted;
    }

    private static void warn(TableSchema schema, String message, Object... namesAndValues) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put(DATASET_FIELD, schema.dataset().datasetName());
        fields.put(TABLE_FIELD, schema.table());
        for (int i = 0; i < namesAndValues.length; i += 2)
            fields.put((String) namesAndValues[i], String.valueOf(namesAndValues[i + 1]));
        // The CH logger has no WARN level, so the severity travels as a field that log queries can filter on.
        fields.put("severity", "WARNING");
        LOG.info(message, fields);
    }

    /**
     * Row counts carry forward from the previous release plus this release's net change, so no table
     * is scanned under the lock. A dataset the previous release has no count for is counted directly.
     */
    private void recordHistory(CouRelease cou, String previousReleaseId, Map<Dataset, Long> netChange)
            throws SQLException {
        JsonNode prior = rowCountsOf(previousReleaseId);
        ObjectNode counts = RuntimeSupport.JSON.createObjectNode();
        for (Dataset dataset : Dataset.values()) {
            JsonNode priorCount = prior.path(dataset.datasetName());
            long count =
                    priorCount.isIntegralNumber()
                            ? priorCount.asLong() + netChange.getOrDefault(dataset, 0L)
                            : countRows(dataset);
            counts.put(dataset.datasetName(), count);
        }
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "INSERT INTO os_data.release_history"
                                + " (release_id, previous, mode, target, row_counts)"
                                + " VALUES (?, ?, 'COU', ?, ?::jsonb)")) {
            statement.setString(1, cou.releaseId());
            statement.setString(2, previousReleaseId);
            statement.setString(3, cou.manifest().target().toString());
            statement.setString(4, counts.toString());
            statement.executeUpdate();
        }
    }

    private JsonNode rowCountsOf(String releaseId) throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "SELECT row_counts FROM os_data.release_history WHERE release_id = ?")) {
            statement.setString(1, releaseId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next()
                        ? RuntimeSupport.JSON.readTree(rows.getString(1))
                        : RuntimeSupport.JSON.missingNode();
            }
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unreadable row_counts for release " + releaseId, e);
        }
    }

    private long countRows(Dataset dataset) throws SQLException {
        String sql = "SELECT count(*) FROM " + schema(dataset).table();
        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private TableSchema schema(Dataset dataset) throws SQLException {
        TableSchema schema = schemas.get(dataset);
        if (schema == null) {
            schema = TableSchema.load(connection, dataset);
            schemas.put(dataset, schema);
        }
        return schema;
    }
}
