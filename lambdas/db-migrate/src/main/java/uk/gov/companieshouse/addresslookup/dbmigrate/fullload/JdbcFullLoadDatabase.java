package uk.gov.companieshouse.addresslookup.dbmigrate.fullload;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import uk.gov.companieshouse.addresslookup.dbmigrate.support.MigrationException;
import uk.gov.companieshouse.addresslookup.dbmigrate.support.MigrationException.Code;

/** {@link FullLoadDatabase} over a schema-owner connection. */
public final class JdbcFullLoadDatabase implements FullLoadDatabase {
    /** The only statements {@link #run} will execute, so no SQL text is ever built from a unit's name. */
    private static final Map<String, String> FULL_LOAD_CALLS = Map.of(
            "full_prepare", "CALL os_ingest.full_prepare(?,?,?,?,?)",
            "full_import_dataset", "CALL os_ingest.full_import_dataset(?,?,?,?,?)",
            "full_check", "CALL os_ingest.full_check(?)",
            "full_build_index", "CALL os_ingest.full_build_index(?,?)",
            "full_record_release", "CALL os_ingest.full_record_release(?)");

    private final Connection connection;
    private final Map<String, String> calls;

    public JdbcFullLoadDatabase(Connection connection) {
        this(connection, FULL_LOAD_CALLS);
    }

    /** Lets the integration test register stand-in procedures. */
    JdbcFullLoadDatabase(Connection connection, Map<String, String> calls) {
        this.connection = connection;
        this.calls = calls;
    }

    @Override
    public Optional<FullLoadRelease> release(String dataPackage, String versionId) {
        return releases(
                "SELECT release_id, package_id, version_id, target"
                        + " FROM os_stage.data_package_manifest WHERE mode = 'FULL'"
                        + " AND package_id = ? AND version_id = ? ORDER BY created_at DESC",
                dataPackage,
                versionId)
                .stream()
                .findFirst();
    }

    @Override
    public Optional<FullLoadRelease> latestFull() {
        // release_history only gets its FULL row from full_record_release, at the end of the index phase,
        // so it cannot see a part-loaded FULL. full_prepare keeps a single FULL manifest row, written
        // when the FULL is prepared and kept once recorded, so it is the latest FULL in every state; the
        // ordering mirrors the target rule full_prepare enforces.
        return releases(
                "SELECT release_id, package_id, version_id, target"
                        + " FROM os_stage.data_package_manifest"
                        + " WHERE mode = 'FULL'"
                        + " ORDER BY target::date DESC, created_at DESC"
                        + " LIMIT 1")
                .stream()
                .findFirst();
    }

    @Override
    public List<String> datasets() {
        return strings("SELECT dataset FROM os_control.schema_contract WHERE enabled ORDER BY dataset");
    }

    @Override
    public Set<String> importedDatasets(String releaseId) {
        // Only datasets the completeness check agrees with the manifest on count as imported, so a
        // ledger row whose rows differ from the manifest is re-selected for import.
        return new LinkedHashSet<>(
                strings("SELECT c.dataset FROM os_ingest.check_release_completeness(?) c WHERE c.status = 'OK'",
                        releaseId));
    }

    @Override
    public Optional<String> importProblem(String releaseId, String dataset) {
        // loaded_rows IS NOT NULL keeps this to datasets that have a ledger row: a dataset with no
        // row is a first import, not a mismatch worth halting on.
        return strings(
                "SELECT format('%s: %s (expected %s, loaded %s)', c.dataset, c.status,"
                        + " c.expected_rows, c.loaded_rows)"
                        + " FROM os_ingest.check_release_completeness(?) c"
                        + " WHERE c.dataset = ? AND c.loaded_rows IS NOT NULL AND c.status <> 'OK'",
                releaseId,
                dataset)
                .stream()
                .findFirst();
    }

    @Override
    public boolean releaseComplete(String releaseId) {
        return !strings("SELECT 'y' WHERE os_ingest.is_release_complete(?)", releaseId).isEmpty();
    }

    @Override
    public List<String> indexNames() {
        return strings(
                "SELECT index_name FROM os_control.index_definition"
                        + " ORDER BY (index_type = 'primary_key') DESC, table_name, index_name");
    }

    @Override
    public Set<String> existingIndexNames() {
        return new LinkedHashSet<>(strings("SELECT indexname FROM pg_indexes WHERE schemaname = 'os_data'"));
    }

    @Override
    public boolean releaseRecorded(String releaseId) {
        return !strings("SELECT release_id FROM os_data.release_history WHERE release_id = ?", releaseId)
                .isEmpty();
    }

    @Override
    public void run(Unit unit, Duration statementTimeout) {
        String call = calls.get(unit.procedure());
        if (call == null)
            throw new IllegalArgumentException("Unknown FULL load procedure " + unit.procedure());
        try {
            connection.setAutoCommit(false);
        } catch (SQLException e) {
            throw new MigrationException(Code.DATABASE_UNAVAILABLE,
                    "Cannot run " + unit.procedure() + " (SQLState " + e.getSQLState() + "): " + e.getMessage(), e);
        }
        try {
            runInTransaction(call, unit, statementTimeout);
        } finally {
            try {
                connection.setAutoCommit(true);
            } catch (SQLException _) {
                // The unit's own outcome is what matters; a failed restore on a connection that may
                // be dead must not replace its exception. The caller closes the connection next.
            }
        }
    }

    /** Every {@link SQLException} becomes a {@link UnitFailedException}; none escapes to the caller. */
    private void runInTransaction(String call, Unit unit, Duration statementTimeout) {
        try (PreparedStatement timeout =
                connection.prepareStatement("SELECT set_config('statement_timeout', ?, true)");
                PreparedStatement statement = connection.prepareStatement(call)) {
            timeout.setString(1, Math.max(1, statementTimeout.toMillis()) + "ms");
            timeout.execute();
            for (int i = 0; i < unit.arguments().size(); i++)
                statement.setString(i + 1, unit.arguments().get(i));
            statement.execute();
            connection.commit();
        } catch (SQLException e) {
            rollbackQuietly();
            throw new UnitFailedException(e.getSQLState(), e.getMessage(), e);
        }
    }

    private void rollbackQuietly() {
        try {
            connection.rollback();
        } catch (SQLException _) {
            // The unit already failed; closing the connection rolls back whatever is left.
        }
    }

    private List<String> strings(String sql, String... parameters) {
        try (PreparedStatement statement = prepare(sql, parameters);
                ResultSet rows = statement.executeQuery()) {
            var values = new ArrayList<String>();
            while (rows.next())
                values.add(rows.getString(1));
            return values;
        } catch (SQLException e) {
            throw readFailure(e);
        }
    }

    private List<FullLoadRelease> releases(String sql, String... parameters) {
        try (PreparedStatement statement = prepare(sql, parameters);
                ResultSet rows = statement.executeQuery()) {
            var values = new ArrayList<FullLoadRelease>();
            while (rows.next())
                values.add(new FullLoadRelease(
                        rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4)));
            return values;
        } catch (SQLException e) {
            throw readFailure(e);
        }
    }

    private PreparedStatement prepare(String sql, String[] parameters) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        for (int i = 0; i < parameters.length; i++)
            statement.setString(i + 1, parameters[i]);
        return statement;
    }

    private MigrationException readFailure(SQLException e) {
        return new MigrationException(Code.DATABASE_UNAVAILABLE,
                "Cannot read FULL load state (SQLState " + e.getSQLState() + "): " + e.getMessage(), e);
    }

    @Override
    public void close() {
        try {
            connection.close();
        } catch (SQLException _) {
            // Nothing is left to do with a connection that will not close.
        }
    }
}
