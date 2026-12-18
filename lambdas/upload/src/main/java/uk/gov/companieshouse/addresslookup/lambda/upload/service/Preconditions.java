package uk.gov.companieshouse.addresslookup.lambda.upload.service;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Optional;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.DatasetCatalog;

/**
 * Checks that a COU can be applied at all: no FULL load may be in progress, a FULL release must
 * already be recorded, and every active table must have the catalog key as its primary key, because
 * the upsert conflicts on it. A FULL in progress means wait; the other failures mean apply nothing
 * and raise NEEDS_ATTENTION.
 */
public final class Preconditions {
    private static final String ANY_RELEASE = "SELECT EXISTS (SELECT 1 FROM os_data.release_history)";

    // Tables (by catalog name and key) whose primary key is missing or is not exactly the catalog key.
    // to_regclass makes a missing table count as missing keys instead of failing the query.
    private static final String MISSING_KEYS =
            "SELECT count(*) FROM unnest(?::text[], ?::text[]) AS t(table_name, key_column)"
                    + " WHERE NOT EXISTS (SELECT 1 FROM pg_constraint con"
                    + " JOIN pg_attribute a ON a.attrelid = con.conrelid AND a.attnum = con.conkey[1]"
                    + " WHERE con.contype = 'p' AND con.conrelid = to_regclass(t.table_name)"
                    + " AND cardinality(con.conkey) = 1 AND a.attname = t.key_column)";

    // full_prepare records a FULL manifest and full_record_release adds its history row: in between,
    // the FULL load owns the active tables even while it does not hold the release lock.
    private static final String FULL_IN_PROGRESS =
            "SELECT EXISTS (SELECT 1 FROM os_stage.data_package_manifest m WHERE m.mode = 'FULL'"
                    + " AND NOT EXISTS (SELECT 1 FROM os_data.release_history h WHERE h.release_id = m.release_id))";

    private Preconditions() {}

    /** @return the reason a COU cannot be applied now, or empty when it can */
    public static Optional<ReasonCode> check(Connection connection) throws SQLException {
        if (!exists(connection, ANY_RELEASE))
            return Optional.of(ReasonCode.NO_FULL_LOADED);
        if (tablesMissingKeys(connection) > 0)
            return Optional.of(ReasonCode.ACTIVE_KEYS_MISSING);
        return Optional.empty();
    }

    /** @return whether a FULL load has been prepared but not yet recorded, so a COU must wait */
    public static boolean fullLoadInProgress(Connection connection) throws SQLException {
        return exists(connection, FULL_IN_PROGRESS);
    }

    private static boolean exists(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getBoolean(1);
        }
    }

    private static long tablesMissingKeys(Connection connection) throws SQLException {
        Object[] tables = Arrays.stream(Dataset.values())
                .map(dataset -> "os_data." + DatasetCatalog.table(dataset).physical())
                .toArray();
        Object[] keys = Arrays.stream(Dataset.values()).map(dataset -> DatasetCatalog.table(dataset).key()).toArray();
        Array tableArray = connection.createArrayOf("text", tables);
        Array keyArray = connection.createArrayOf("text", keys);
        try (PreparedStatement statement = connection.prepareStatement(MISSING_KEYS)) {
            statement.setArray(1, tableArray);
            statement.setArray(2, keyArray);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        } finally {
            tableArray.free();
            keyArray.free();
        }
    }
}
