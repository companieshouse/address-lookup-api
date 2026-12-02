package uk.gov.companieshouse.addresslookup.dashboard;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import uk.gov.companieshouse.addresslookup.dashboard.DashboardSnapshot.SyncUpdate;
import uk.gov.companieshouse.addresslookup.dashboard.DashboardSnapshot.TableChange;
import uk.gov.companieshouse.addresslookup.dashboard.DashboardSnapshot.TableMetric;

@Repository
public class DashboardRepository {

  private final JdbcClient jdbc;
  private final Clock clock;

  public DashboardRepository(JdbcClient jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public DashboardSnapshot snapshot() {
    return snapshot(30);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public DashboardSnapshot snapshot(int days) {
    Instant asOf = clock.instant();
    Instant from = asOf.minus(days, ChronoUnit.DAYS);
    Instant lastUpdated =
        jdbc.sql(
                """
                SELECT applied_at FROM os_data.release_history WHERE applied_at <= :asOf
                ORDER BY applied_at DESC, release_id DESC LIMIT 1
                """)
            .param("asOf", OffsetDateTime.ofInstant(asOf, java.time.ZoneOffset.UTC))
            .query(OffsetDateTime.class)
            .optional()
            .map(OffsetDateTime::toInstant)
            .orElse(null);
    List<TableMetric> tables =
        jdbc.sql(
                """
                SELECT c.dataset, c.active_table,
                       (latest.row_counts ->> c.dataset)::bigint AS total_rows, latest.applied_at
                FROM os_control.schema_contract c
                LEFT JOIN LATERAL (
                    SELECT h.row_counts, h.applied_at
                    FROM os_data.release_history h
                    WHERE jsonb_exists(h.row_counts, c.dataset) AND h.applied_at <= :asOf
                    ORDER BY h.applied_at DESC, h.release_id DESC
                    LIMIT 1
                ) latest ON true
                WHERE c.enabled
                ORDER BY c.dataset
                """)
            .param("asOf", OffsetDateTime.ofInstant(asOf, java.time.ZoneOffset.UTC))
            .query((rs, row) ->
                new TableMetric(
                    rs.getString("dataset"),
                    rs.getString("active_table"),
                    rs.getObject("total_rows", Long.class),
                    rs.getObject("applied_at", OffsetDateTime.class) == null
                        ? null
                        : rs.getObject("applied_at", OffsetDateTime.class).toInstant()))
            .list();

    List<HistoryRow> history =
        jdbc.sql(
                """
                SELECT h.release_id, m.package_id, m.version_id, h.mode, h.applied_at,
                       counts.key AS dataset, counts.value::bigint AS total_rows
                FROM os_data.release_history h
                LEFT JOIN os_stage.data_package_manifest m ON m.release_id = h.release_id
                LEFT JOIN LATERAL jsonb_each_text(h.row_counts) counts ON true
                WHERE h.applied_at >= :from AND h.applied_at <= :asOf
                ORDER BY h.applied_at DESC, h.release_id DESC, counts.key
                """)
            .param("from", OffsetDateTime.ofInstant(from, java.time.ZoneOffset.UTC))
            .param("asOf", OffsetDateTime.ofInstant(asOf, java.time.ZoneOffset.UTC))
            .query((rs, row) ->
                new HistoryRow(
                    rs.getString("release_id"),
                    rs.getString("package_id"),
                    rs.getString("version_id"),
                    rs.getString("mode"),
                    rs.getObject("applied_at", OffsetDateTime.class).toInstant(),
                    rs.getString("dataset"),
                    rs.getObject("total_rows", Long.class)))
            .list();

    List<SyncUpdate> updates =
        history.stream()
            .collect(
                Collectors.groupingBy(
                    HistoryRow::releaseId, LinkedHashMap::new, Collectors.toList()))
            .values()
            .stream()
            .map(rows -> {
              HistoryRow first = rows.getFirst();
              List<TableChange> changes =
                  rows.stream()
                      .filter(row -> row.dataset() != null)
                      .map(row -> new TableChange(row.dataset(), row.totalRows(), null, null, null))
                      .toList();
              return new SyncUpdate(
                  first.releaseId(),
                  first.packageId(),
                  first.versionId(),
                  first.mode(),
                  first.completedAt(),
                  changes);
            })
            .toList();
    return new DashboardSnapshot(asOf, from, days, lastUpdated, tables, updates);
  }

  private record HistoryRow(
      String releaseId,
      String packageId,
      String versionId,
      String mode,
      Instant completedAt,
      String dataset,
      Long totalRows) {}
}
