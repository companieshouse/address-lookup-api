package uk.gov.companieshouse.addresslookup.lambda.upload.service;

import java.sql.Array;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/** Reads Upload's position: the tail of os_data.release_history. */
public final class ReleaseJournal {
    // The aggregate always returns one row, so an empty history reads as all-NULL. The tail order is
    // the one rule for "last applied": latest target, then latest applied_at, then release_id.
    private static final String SELECT_TAIL =
            "SELECT t.release_id, t.target::date AS target, m.last_applied_at"
                    + " FROM (SELECT max(applied_at) AS last_applied_at FROM os_data.release_history) m"
                    + " LEFT JOIN LATERAL (SELECT release_id, target FROM os_data.release_history"
                    + " ORDER BY target::date DESC, applied_at DESC, release_id DESC LIMIT 1) t ON true";

    private static final String SELECT_APPLIED =
            "SELECT release_id FROM os_data.release_history WHERE release_id = ANY(?)";

    private ReleaseJournal() {}

    /**
     * @param lastAppliedTarget the target of the most recent applied release, or null when none
     * @param lastAppliedReleaseId its release_id, the {@code previous} of the next release
     * @param lastAppliedAt the latest applied_at of any release, or null when none
     */
    public record State(LocalDate lastAppliedTarget, String lastAppliedReleaseId, Instant lastAppliedAt) {}

    /** Reads the tail of release_history: one row, whatever the history's length. */
    public static State read(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_TAIL);
                ResultSet rows = statement.executeQuery()) {
            rows.next();
            Date target = rows.getDate("target");
            Timestamp appliedAt = rows.getTimestamp("last_applied_at");
            return new State(
                    target == null ? null : target.toLocalDate(),
                    rows.getString("release_id"),
                    appliedAt == null ? null : appliedAt.toInstant());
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
