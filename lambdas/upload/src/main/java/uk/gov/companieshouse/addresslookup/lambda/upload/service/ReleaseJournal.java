package uk.gov.companieshouse.addresslookup.lambda.upload.service;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/** Reads Upload's position: the tail of os_data.release_history. */
public final class ReleaseJournal {
    // The one rule for "last applied": latest target, then latest applied_at, then release_id.
    private static final String SELECT_TAIL =
            "SELECT release_id, target::date AS target FROM os_data.release_history"
                    + " ORDER BY target::date DESC, applied_at DESC, release_id DESC LIMIT 1";

    private static final String SELECT_APPLIED =
            "SELECT release_id FROM os_data.release_history WHERE release_id = ANY(?)";

    private ReleaseJournal() {}

    /**
     * @param lastAppliedTarget the target of the most recent applied release, or null when none
     * @param lastAppliedReleaseId its release_id, the {@code previous} of the next release
     */
    public record State(LocalDate lastAppliedTarget, String lastAppliedReleaseId) {}

    /** Reads the tail of release_history: one row, whatever the history's length. */
    public static State read(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_TAIL);
                ResultSet rows = statement.executeQuery()) {
            if (!rows.next())
                return new State(null, null);
            return new State(rows.getDate("target").toLocalDate(), rows.getString("release_id"));
        }
    }

    /** @return those of {@code releaseIds} already recorded in release_history, for idempotency */
    public static Set<String> applied(Connection connection, Collection<String> releaseIds) throws SQLException {
        if (releaseIds.isEmpty())
            return Set.of();
        var applied = new HashSet<String>();
        Array ids = connection.createArrayOf("text", releaseIds.toArray());
        try (PreparedStatement statement = connection.prepareStatement(SELECT_APPLIED)) {
            statement.setArray(1, ids);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next())
                    applied.add(rows.getString(1));
            }
        } finally {
            ids.free();
        }
        return Set.copyOf(applied);
    }
}
