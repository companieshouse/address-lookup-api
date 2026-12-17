package uk.gov.companieshouse.addresslookup.dboperation.migration;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import uk.gov.companieshouse.addresslookup.dboperation.bundle.SnapshotZipExtractor;
import uk.gov.companieshouse.addresslookup.dboperation.flyway.FlywayRunner;

/** The result of one successful Flyway command; {@link #toMap()} is its API response. */
public record MigrationOutcome(
        MigrationRequest request,
        String snapshotBucket,
        SnapshotZipExtractor.ExtractedSnapshot snapshot,
        FlywayRunner.Outcome flyway,
        long durationMillis) {

    /** Every outcome is a success: every failure is thrown as a {@code MigrationException}. */
    public static final String SUCCESS_STATUS = "SUCCESS";

    private static final String APPLIED = "applied";
    private static final String REPAIRED = "repaired";
    private static final String PENDING = "pending";

    public String schemaVersion() {
        return flyway.latestAppliedSchemaVersion();
    }

    /** The migrations the command reported, such as {@code applied=[V1__a.sql]}; empty when there are none. */
    public String summary() {
        return switch (request.command()) {
            case MIGRATE -> describe(APPLIED, flyway.appliedScriptFileNames());
            case REPAIR -> describe(REPAIRED, flyway.repairedScriptFileNames());
            case INFO, VALIDATE -> describe(PENDING, flyway.pendingScriptFileNames());
        };
    }

    private static String describe(String field, List<String> migrations) {
        return migrations == null ? "" : field + "=" + migrations;
    }

    public Map<String, Object> toMap() {
        var result = new LinkedHashMap<String, Object>();
        result.put("status", SUCCESS_STATUS);
        result.put("command", request.command().wireName());
        result.put(
                "snapshot",
                Map.of(
                        "bucket",
                        snapshotBucket,
                        "key",
                        request.key(),
                        "versionId",
                        request.versionId(),
                        "sha256",
                        snapshot.zipFileSha256(),
                        "bytes",
                        snapshot.copiedZipFileBytes(),
                        "files",
                        snapshot.sqlFileCount()));
        result.put("schemaVersion", schemaVersion());
        switch (request.command()) {
            case MIGRATE -> result.put(APPLIED, flyway.appliedScriptFileNames());
            case REPAIR -> {
                result.put(REPAIRED, flyway.repairedScriptFileNames());
                result.put("repairActions", flyway.repairActions());
            }
            case INFO -> result.put(PENDING, flyway.pendingScriptFileNames());
            case VALIDATE -> {
                // Always true here, because FlywayRunner throws VALIDATION_FAILED when validation
                // fails.
                result.put("valid", true);
                result.put(PENDING, flyway.pendingScriptFileNames());
            }
        }
        result.put("durationMs", durationMillis);
        return result;
    }
}
