package uk.gov.companieshouse.addresslookup.dashboard;

import java.time.Instant;
import java.util.List;

public record DashboardSnapshot(
    Instant asOf,
    Instant historyFrom,
    int historyDays,
    Instant lastUpdated,
    List<TableMetric> tables,
    List<SyncUpdate> updates) {

  public record TableMetric(
      String dataset, String tableName, Long totalRows, Instant lastUpdated) {}

  public record SyncUpdate(
      String releaseId,
      String packageId,
      String versionId,
      String mode,
      Instant completedAt,
      List<TableChange> tables) {}

  public record TableChange(
      String dataset, Long totalRows, Long added, Long deleted, Long updated) {}
}
