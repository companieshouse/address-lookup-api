package uk.gov.companieshouse.addresslookup.lambda.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.FULL_ID;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.FULL_TARGET;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.PACKAGE_ID;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.admin;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.assertRow;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.captureStructuredLogs;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.columnsOf;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.count;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.csv;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.row;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.schemaVersion;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.seedFull;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.stopCapturingStructuredLogs;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.stream;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.structuredField;
import static uk.gov.companieshouse.addresslookup.lambda.upload.UploadItSupport.uploadUser;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.addresslookup.lambda.upload.apply.CouApplier;
import uk.gov.companieshouse.addresslookup.lambda.upload.apply.TableSchema;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.CouCsvReader;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.CouRejectedException;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.DatasetLoad;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.CouRelease;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.Preconditions;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.ReleaseJournal;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.UploadManifest;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.DatasetCatalog;
import uk.gov.companieshouse.release.model.OrderSummary;

/**
 * Proves the COU apply against the real migrations on PostGIS: the chain, the rollback paths, the
 * preconditions, idempotency, the release-lock try and the FULL-in-progress guard, the geometry SRIDs and the
 * sufficiency of the {@code als_upload} grants (V2026.006 and V2026.011).
 */
class UploadCouApplyIT {
    @BeforeEach
    void resetData() throws Exception {
        UploadItSupport.resetData();
    }

    @Test
    void appliesCouAfterFullChainingPreviousAndProvingGrants() throws Exception {
        seedFull(List.of(1L));
        var cou = cou("cou-1", LocalDate.of(2026, 12, 1), FULL_TARGET);
        var loads =
                List.of(
                        load(
                                Dataset.ADD_GB_BUILTADDRESS,
                                row(
                                        Dataset.ADD_GB_BUILTADDRESS,
                                        1L,
                                        "Modified Attributes",
                                        Map.of(
                                                "description", "updated",
                                                "easting", "450123.45",
                                                "northing", "300678.90"))),
                        load(
                                Dataset.ADD_ISL_BUILTADDRESS,
                                row(
                                        Dataset.ADD_ISL_BUILTADDRESS,
                                        1L,
                                        "End Of Life",
                                        Map.of("versionavailabletodate", "2026-12-01 00:00:00"))),
                        // ISL proves the longitude/latitude rebuild into EPSG:4258.
                        load(
                                Dataset.ADD_ISL_PREBUILDADDRESS,
                                row(
                                        Dataset.ADD_ISL_PREBUILDADDRESS,
                                        7L,
                                        "New",
                                        Map.of(
                                                "longitude", "-1.5000000",
                                                "latitude", "52.5000000"))));

        String rid = cou.releaseId();
        // Applied through the als_upload login: proves the V2026.006/V2026.011 grants suffice.
        try (Connection connection = uploadUser()) {
            assertEquals(
                    CouApplier.Outcome.APPLIED,
                    apply(connection, cou, loads, FULL_ID, FULL_TARGET));
        }

        try (Connection connection = admin()) {
            assertRow(
                    connection,
                    "os_data.add_gb_builtaddress",
                    "uprn = 1",
                    "description = 'updated' AND release_id = '" + rid + "'"
                            + " AND ST_SRID(geometry) = 27700 AND ST_X(geometry) = 450123.45"
                            + " AND ST_Y(geometry) = 300678.90");
            assertEquals(0, count(connection, "os_data.add_isl_builtaddress", "uprn = 1"));
            assertRow(
                    connection,
                    "os_data.add_isl_prebuildaddress",
                    "uprn = 7",
                    "ST_SRID(geometry) = 4258 AND ST_X(geometry) = -1.5 AND ST_Y(geometry) = 52.5");
            assertRow(
                    connection,
                    "os_data.release_history",
                    "release_id = '" + rid + "'",
                    "previous = '" + FULL_ID + "' AND mode = 'COU' AND target = '2026-12-01'"
                            + " AND row_counts = '{\"add_gb_builtaddress\": 1, \"add_gb_prebuildaddress\": 1,"
                            + " \"add_gb_royalmailaddress\": 1, \"add_isl_builtaddress\": 0,"
                            + " \"add_isl_prebuildaddress\": 2, \"add_isl_royalmailaddress\": 1}'::jsonb");
            // Every dataset is ledgered, including those with no changes.
            assertEquals(6, count(connection, "os_stage.import_ledger", "release_id = '" + rid + "'"));
            assertEquals(
                    1,
                    count(
                            connection,
                            "os_stage.data_package_manifest",
                            "release_id = '" + rid + "' AND previous = '" + FULL_ID + "'"));
        }
    }

    @Test
    void continuityGapAppliesNothingAndNeedsAttention() throws Exception {
        seedFull(List.of(1L));
        // validFromDate does not continue the FULL target.
        var gapped = cou("cou-gap", LocalDate.of(2026, 12, 1), LocalDate.of(2026, 11, 25));
        var decision =
                uk.gov.companieshouse.addresslookup.lambda.upload.service.ReleaseSelector.select(
                        List.of(gapped), FULL_TARGET, java.util.Set.of(FULL_ID), java.time.Instant.now());
        assertTrue(
                decision instanceof uk.gov.companieshouse.addresslookup.lambda.upload.service.ReleaseSelector.Decision.NeedsAttention attention
                        && attention.reason() == ReasonCode.COU_CONTINUITY_GAP);

        try (Connection connection = admin()) {
            assertEquals(0, count(connection, "os_data.release_history", "mode = 'COU'"));
            assertEquals(FULL_TARGET, ReleaseJournal.read(connection).lastAppliedTarget());
        }
    }

    @Test
    void rowCountDifferingFromTheManifestNeedsAttentionAndChangesNothing() throws Exception {
        seedFull(List.of(1L));
        var honest = load(Dataset.ADD_GB_BUILTADDRESS, row(Dataset.ADD_GB_BUILTADDRESS, 1L, "New"));
        var loads = allDatasets(List.of(honest));
        // The OS manifest claims one more row than the CSV holds.
        var cou = withRecordCounts(cou("cou-bad", LocalDate.of(2026, 12, 1), FULL_TARGET), loads, 1);
        String rid = cou.releaseId();

        try (Connection connection = uploadUser()) {
            var applier = new CouApplier(connection, 500);
            var e = assertThrows(
                    CouRejectedException.class, () -> applier.apply(cou, loads, FULL_ID, FULL_TARGET));
            assertEquals(ReasonCode.INVALID_COU, e.reasonCode());
            assertTrue(e.getMessage().contains("ROW_COUNT_MISMATCH"), e.getMessage());
            assertTrue(connection.getAutoCommit(), "auto-commit restored after the rollback");
        }

        try (Connection connection = admin()) {
            assertEquals(0, count(connection, "os_data.release_history", "release_id = '" + rid + "'"));
            assertEquals(0, count(connection, "os_stage.import_ledger", "release_id = '" + rid + "'"));
            assertEquals(0, count(connection, "os_stage.data_package_manifest", "release_id = '" + rid + "'"));
            assertRow(connection, "os_data.add_gb_builtaddress", "uprn = 1", "release_id = '" + FULL_ID + "'");
        }
    }

    @Test
    void unparsableValueIsRejectedNamingTheKeyAndColumnButNotTheValue() throws Exception {
        seedFull(List.of(1L));
        var cou = cou("cou-nan", LocalDate.of(2026, 12, 1), FULL_TARGET);
        var loads =
                List.of(
                        load(
                                Dataset.ADD_GB_BUILTADDRESS,
                                row(Dataset.ADD_GB_BUILTADDRESS, 2L, "New", Map.of("easting", "not-a-number"))));

        try (Connection connection = uploadUser()) {
            var e =
                    assertThrows(
                            CouRejectedException.class,
                            () -> apply(connection, cou, loads, FULL_ID, FULL_TARGET));
            assertEquals(ReasonCode.INVALID_COU, e.reasonCode());
            assertEquals(Dataset.ADD_GB_BUILTADDRESS, e.dataset());
            assertTrue(e.getMessage().contains("key 2"), e.getMessage());
            assertTrue(e.getMessage().contains("easting"), e.getMessage());
            assertFalse(e.getMessage().contains("not-a-number"), e.getMessage());
        }

        try (Connection connection = admin()) {
            assertEquals(0, count(connection, "os_data.release_history", "mode = 'COU'"));
            assertEquals(0, count(connection, "os_data.add_gb_builtaddress", "uprn = 2"));
        }
    }

    @Test
    void valueTooLongForItsColumnIsRejectedNamingTheKeyAndColumnButNotTheValue() throws Exception {
        seedFull(List.of(1L));
        String column = firstVarcharColumn(Dataset.ADD_GB_BUILTADDRESS);
        String tooLong = "y".repeat(10_000);
        var cou = cou("cou-long", LocalDate.of(2026, 12, 1), FULL_TARGET);
        var loads =
                List.of(
                        load(
                                Dataset.ADD_GB_BUILTADDRESS,
                                row(Dataset.ADD_GB_BUILTADDRESS, 2L, "New", Map.of(column, tooLong))));

        try (Connection connection = uploadUser()) {
            var e =
                    assertThrows(
                            CouRejectedException.class,
                            () -> apply(connection, cou, loads, FULL_ID, FULL_TARGET));
            assertEquals(ReasonCode.INVALID_COU, e.reasonCode());
            assertTrue(e.getMessage().contains("key 2: column " + column + " is longer than"), e.getMessage());
            assertFalse(e.getMessage().contains(tooLong), "the value is never echoed");
        }

        try (Connection connection = admin()) {
            assertEquals(0, count(connection, "os_data.release_history", "mode = 'COU'"));
            assertEquals(0, count(connection, "os_data.add_gb_builtaddress", "uprn = 2"));
        }
    }

    @Test
    void largeBatchSizeIsCappedToThePostgresBindParameterLimit() throws Exception {
        seedFull(List.of(1L));
        var cou = cou("cou-big", LocalDate.of(2026, 12, 1), FULL_TARGET);
        int newRows = 1_200;
        var csv = new StringBuilder(DatasetCatalog.table(Dataset.ADD_GB_BUILTADDRESS).header()).append('\n');
        for (long key = 2; key < 2 + newRows; key++)
            csv.append(row(Dataset.ADD_GB_BUILTADDRESS, key, "New").split("\n")[1]).append('\n');
        var loads = List.of(load(Dataset.ADD_GB_BUILTADDRESS, csv.toString()));

        try (Connection connection = uploadUser()) {
            // 1,200 rows of 58 parameters in one statement would exceed 65,535.
            assertEquals(
                    CouApplier.Outcome.APPLIED, apply(connection, cou, loads, FULL_ID, FULL_TARGET, 10_000));
        }

        try (Connection connection = admin()) {
            assertEquals(1 + newRows, count(connection, "os_data.add_gb_builtaddress"));
            assertRow(
                    connection,
                    "os_data.release_history",
                    "release_id = '" + cou.releaseId() + "'",
                    "(row_counts->>'add_gb_builtaddress')::bigint = " + (1 + newRows));
        }
    }

    @Test
    void deletesAndUpsertsSpanningSeveralChunksAllApply() throws Exception {
        // TableWriter.DELETE_CHUNK_SIZE is 10,000 keys, and deletes keep the CSV's order, so the
        // 10,001st key is alone in the second DELETE ... = ANY(?) chunk.
        long lastDeleted = 10_001;
        seedFull(List.of(1L, lastDeleted));
        var cou = cou("cou-chunks", LocalDate.of(2026, 12, 1), FULL_TARGET);
        var csv = new StringBuilder(DatasetCatalog.table(Dataset.ADD_GB_BUILTADDRESS).header()).append('\n');
        for (long key = 1; key <= lastDeleted; key++)
            csv.append(row(
                    Dataset.ADD_GB_BUILTADDRESS,
                    key,
                    "End Of Life",
                    Map.of("versionavailabletodate", "2026-12-01 00:00:00"))
                    .split("\n")[1])
                    .append('\n');
        for (long key = 20_001; key <= 20_003; key++)
            csv.append(row(Dataset.ADD_GB_BUILTADDRESS, key, "New").split("\n")[1]).append('\n');
        var loads = List.of(load(Dataset.ADD_GB_BUILTADDRESS, csv.toString()));

        try (Connection connection = uploadUser()) {
            // Batch size 2: the three upserts run as two chunks.
            assertEquals(CouApplier.Outcome.APPLIED, apply(connection, cou, loads, FULL_ID, FULL_TARGET, 2));
        }

        try (Connection connection = admin()) {
            assertEquals(0, count(connection, "os_data.add_gb_builtaddress", "uprn IN (1, " + lastDeleted + ")"));
            assertEquals(3, count(connection, "os_data.add_gb_builtaddress", "uprn BETWEEN 20001 AND 20003"));
            assertRow(
                    connection,
                    "os_data.release_history",
                    "release_id = '" + cou.releaseId() + "'",
                    "(row_counts->>'add_gb_builtaddress')::bigint = 3");
        }
    }

    @Test
    void missingPreviousRowCountsAreCountedFromTheTables() throws Exception {
        seedFull(List.of(1L, 2L));
        try (Connection connection = admin(); Statement statement = connection.createStatement()) {
            statement.execute("UPDATE os_data.release_history SET row_counts = '{}'::jsonb");
        }
        var cou = cou("cou-recount", LocalDate.of(2026, 12, 1), FULL_TARGET);
        var loads = List.of(load(Dataset.ADD_GB_BUILTADDRESS, row(Dataset.ADD_GB_BUILTADDRESS, 3L, "New")));

        try (Connection connection = uploadUser()) {
            assertEquals(CouApplier.Outcome.APPLIED, apply(connection, cou, loads, FULL_ID, FULL_TARGET));
        }

        try (Connection connection = admin()) {
            assertRow(
                    connection,
                    "os_data.release_history",
                    "release_id = '" + cou.releaseId() + "'",
                    "(row_counts->>'add_gb_builtaddress')::bigint = 3"
                            + " AND (row_counts->>'add_isl_royalmailaddress')::bigint = 2");
        }
    }

    @Test
    void preconditionsRaiseNeedlesAttention() throws Exception {
        try (Connection connection = admin()) {
            assertEquals(Optional.of(ReasonCode.NO_FULL_LOADED), Preconditions.check(connection));
        }
        seedFull(List.of(1L));
        try (Connection connection = admin()) {
            assertEquals(Optional.empty(), Preconditions.check(connection));
            // Drop one primary key: the upsert conflict target would be missing.
            try (Statement drop = connection.createStatement()) {
                drop.execute("ALTER TABLE os_data.add_gb_builtaddress DROP CONSTRAINT " + primaryKeyName(connection));
            }
            assertEquals(Optional.of(ReasonCode.ACTIVE_KEYS_MISSING), Preconditions.check(connection));
        }
    }

    @Test
    void aPrimaryKeyThatIsNotExactlyTheCatalogKeyIsMissingKeys() throws Exception {
        seedFull(List.of(1L));
        try (Connection connection = admin(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE os_data.add_gb_builtaddress DROP CONSTRAINT " + primaryKeyName(connection));
            // A composite key still contains uprn, but ON CONFLICT (uprn) cannot use it.
            statement.execute(
                    "ALTER TABLE os_data.add_gb_builtaddress ADD CONSTRAINT wrong_pkey PRIMARY KEY (uprn, release_id)");
            try {
                assertEquals(Optional.of(ReasonCode.ACTIVE_KEYS_MISSING), Preconditions.check(connection));
            } finally {
                // resetData restores the catalog key only when no primary key is left.
                statement.execute("ALTER TABLE os_data.add_gb_builtaddress DROP CONSTRAINT wrong_pkey");
            }
        }
    }

    @Test
    void aFullLoadBetweenItsUnitsMakesTheApplyBusyAndChangesNothing() throws Exception {
        seedFull(List.of(1L));
        // full_prepare has recorded the next FULL manifest; full_record_release has not run yet.
        try (Connection connection = admin(); Statement statement = connection.createStatement()) {
            statement.execute(
                    "INSERT INTO os_stage.data_package_manifest"
                            + " (release_id, mode, target, package_id, version_id, datasets)"
                            + " VALUES ('full-next', 'FULL', '2026-12-05', '" + PACKAGE_ID + "', 'v9', '[]'::jsonb)");
            assertTrue(Preconditions.fullLoadInProgress(connection));
        }
        var cou = cou("cou-mid-full", LocalDate.of(2026, 12, 1), FULL_TARGET);
        var loads = List.of(load(Dataset.ADD_GB_BUILTADDRESS, row(Dataset.ADD_GB_BUILTADDRESS, 2L, "New")));

        try (Connection connection = uploadUser()) {
            assertEquals(CouApplier.Outcome.BUSY, apply(connection, cou, loads, FULL_ID, FULL_TARGET));
        }

        try (Connection connection = admin()) {
            assertEquals(0, count(connection, "os_data.release_history", "mode = 'COU'"));
            assertEquals(0, count(connection, "os_data.add_gb_builtaddress", "uprn = 2"));
        }
    }

    @Test
    void aRecordedFullIsNotAFullLoadInProgress() throws Exception {
        seedFull(List.of(1L));
        try (Connection connection = admin(); Statement statement = connection.createStatement()) {
            statement.execute(
                    "INSERT INTO os_stage.data_package_manifest"
                            + " (release_id, mode, target, package_id, version_id, datasets)"
                            + " VALUES ('" + FULL_ID + "', 'FULL', '" + FULL_TARGET + "', '" + PACKAGE_ID
                            + "', 'v1', '[]'::jsonb)");
            assertFalse(Preconditions.fullLoadInProgress(connection));
        }
    }

    @Test
    void rerunIsIdempotent() throws Exception {
        seedFull(List.of(1L));
        var cou = cou("cou-twice", LocalDate.of(2026, 12, 1), FULL_TARGET);
        var loads = List.of(load(Dataset.ADD_GB_BUILTADDRESS, row(Dataset.ADD_GB_BUILTADDRESS, 1L, "New")));

        String rid = cou.releaseId();
        try (Connection connection = uploadUser()) {
            assertEquals(
                    CouApplier.Outcome.APPLIED, apply(connection, cou, loads, FULL_ID, FULL_TARGET));
        }
        try (Connection connection = uploadUser()) {
            // The release is already in release_history: stale, apply nothing again.
            assertEquals(
                    CouApplier.Outcome.STALE, apply(connection, cou, loads, FULL_ID, FULL_TARGET));
        }

        try (Connection connection = admin()) {
            assertEquals(1, count(connection, "os_data.release_history", "release_id = '" + rid + "'"));
            assertEquals(1, count(connection, "os_data.add_gb_builtaddress"));
            assertEquals(6, count(connection, "os_stage.import_ledger", "release_id = '" + rid + "'"));
        }
    }

    @Test
    void invalidCouIsRejectedBeforeTouchingTheDatabase() throws Exception {
        seedFull(List.of(1L));
        var total = new AtomicLong();
        var reader = new CouCsvReader(Dataset.ADD_GB_BUILTADDRESS, total, 1000);

        var version = schemaVersion(Dataset.ADD_GB_BUILTADDRESS);
        var badChangetype = stream(csv(row(Dataset.ADD_GB_BUILTADDRESS, 1L, "Repainted")));
        var e = assertThrows(CouRejectedException.class, () -> reader.read(badChangetype, version));
        assertEquals(ReasonCode.INVALID_COU, e.reasonCode());

        var wrongHeader =
                stream(csv(row(Dataset.ADD_GB_BUILTADDRESS, 1L, "New")).replace("changetype", "changename"));
        var e2 = assertThrows(CouRejectedException.class, () -> reader.read(wrongHeader, version));
        assertEquals(ReasonCode.SCHEMA_UNSUPPORTED, e2.reasonCode());

        try (Connection connection = admin()) {
            assertEquals(0, count(connection, "os_data.release_history", "mode = 'COU'"));
            assertEquals(0, count(connection, "os_stage.import_ledger"));
            assertEquals(1, count(connection, "os_data.add_gb_builtaddress"));
        }
    }

    @Test
    void applyWhileAnotherHoldsTheReleaseLockIsBusyAtOnceAndChangesNothing() throws Exception {
        seedFull(List.of(1L));
        var cou = cou("cou-race", LocalDate.of(2026, 12, 1), FULL_TARGET);
        var loads =
                List.of(load(Dataset.ADD_GB_BUILTADDRESS, row(Dataset.ADD_GB_BUILTADDRESS, 1L, "New")));

        try (Connection holder = admin()) {
            holder.setAutoCommit(false);
            try (Statement statement = holder.createStatement()) {
                statement.execute("SELECT pg_advisory_xact_lock(os_ingest.release_lock_key())");
            }
            try (Connection worker = uploadUser()) {
                // try-lock: returns at once instead of queueing behind the holder.
                assertEquals(CouApplier.Outcome.BUSY, apply(worker, cou, loads, FULL_ID, FULL_TARGET));
                assertTrue(worker.getAutoCommit(), "auto-commit restored after the rollback");
            }
            holder.commit();
        }
        try (Connection connection = uploadUser()) {
            assertEquals(CouApplier.Outcome.APPLIED, apply(connection, cou, loads, FULL_ID, FULL_TARGET));
        }
    }

    @Test
    void couSequenceReachesTheSameStateAsTheEquivalentFull() throws Exception {
        seedFull(List.of(1L, 2L));
        var day = FULL_TARGET;
        var first = cou("cou-s1", day.plusDays(1), day);
        var second = cou("cou-s2", day.plusDays(2), day.plusDays(1));
        var third = cou("cou-s3", day.plusDays(3), day.plusDays(2));

        try (Connection connection = uploadUser()) {
            assertEquals(
                    CouApplier.Outcome.APPLIED,
                    apply(
                            connection,
                            first,
                            List.of(
                                    load(
                                            Dataset.ADD_GB_BUILTADDRESS,
                                            row(
                                                    Dataset.ADD_GB_BUILTADDRESS,
                                                    1L,
                                                    "Modified Attributes",
                                                    Map.of("description", "edited")))),
                            FULL_ID,
                            day));
            assertEquals(
                    CouApplier.Outcome.APPLIED,
                    apply(
                            connection,
                            second,
                            List.of(
                                    load(
                                            Dataset.ADD_GB_BUILTADDRESS,
                                            row(
                                                    Dataset.ADD_GB_BUILTADDRESS,
                                                    2L,
                                                    "End Of Life",
                                                    Map.of(
                                                            "versionavailabletodate",
                                                            day.plusDays(2) + " 00:00:00")))),
                            first.releaseId(),
                            day.plusDays(1)));
            assertEquals(
                    CouApplier.Outcome.APPLIED,
                    apply(
                            connection,
                            third,
                            List.of(load(Dataset.ADD_GB_BUILTADDRESS, row(Dataset.ADD_GB_BUILTADDRESS, 3L, "New"))),
                            second.releaseId(),
                            day.plusDays(2)));
        }

        try (Connection connection = admin()) {
            // The equivalent FULL of day+3 holds exactly keys 1 (edited) and 3.
            assertEquals(2, count(connection, "os_data.add_gb_builtaddress"));
            assertRow(connection, "os_data.add_gb_builtaddress", "uprn = 1", "description = 'edited'");
            assertRow(
                    connection,
                    "os_data.add_gb_builtaddress",
                    "uprn = 3",
                    "release_id = '" + third.releaseId() + "'");
            assertEquals(0, count(connection, "os_data.add_gb_builtaddress", "uprn = 2"));
            // Carried forward incrementally: 2 - 1 deleted + 1 inserted.
            assertRow(
                    connection,
                    "os_data.release_history",
                    "release_id = '" + third.releaseId() + "'",
                    "(row_counts->>'add_gb_builtaddress')::bigint = 2"
                            + " AND (row_counts->>'add_isl_builtaddress')::bigint = 2");
            var journal = ReleaseJournal.read(connection);
            assertEquals(day.plusDays(3), journal.lastAppliedTarget());
            assertEquals(third.releaseId(), journal.lastAppliedReleaseId());
            assertEquals(
                    java.util.Set.of(FULL_ID, first.releaseId(), third.releaseId()),
                    ReleaseJournal.applied(connection, List.of(FULL_ID, first.releaseId(), third.releaseId(), "unknown")));
        }
    }

    @Test
    void uploadRoleCanApplyButCannotTruncateOrCreateTables() throws Exception {
        seedFull(List.of(1L));
        try (Connection connection = uploadUser(); Statement statement = connection.createStatement()) {
            var truncate =
                    assertThrows(
                            SQLException.class,
                            () -> statement.execute("TRUNCATE os_data.add_gb_builtaddress"));
            assertEquals("42501", truncate.getSQLState());
            var ddl =
                    assertThrows(
                            SQLException.class,
                            () -> statement.execute("CREATE TABLE os_data.not_allowed (x int)"));
            assertEquals("42501", ddl.getSQLState());
        }
    }

    @ParameterizedTest(name = "target {0}")
    @ValueSource(strings = {"2026-11-29", "2026-11-30"})
    void targetNotAfterTheLastAppliedIsStaleEvenUnderTheLock(String target) throws Exception {
        seedFull(List.of(1L));
        // Bypasses the selector: the applier's own guard must refuse an earlier or equal target.
        var cou = cou("cou-not-later", LocalDate.parse(target), FULL_TARGET);
        var loads = List.of(load(Dataset.ADD_GB_BUILTADDRESS, row(Dataset.ADD_GB_BUILTADDRESS, 2L, "New")));

        try (Connection connection = uploadUser()) {
            assertEquals(CouApplier.Outcome.STALE, apply(connection, cou, loads, FULL_ID, FULL_TARGET));
        }
        try (Connection connection = admin()) {
            assertEquals(0, count(connection, "os_data.release_history", "mode = 'COU'"));
            assertEquals(0, count(connection, "os_stage.import_ledger"));
            assertEquals(1, count(connection, "os_data.add_gb_builtaddress"));
        }
    }

    @Test
    void deleteOfAnAbsentKeyAndNewForAPresentKeyAreCountedAndWarned() throws Exception {
        seedFull(List.of(1L));
        var cou = cou("cou-surprises", LocalDate.of(2026, 12, 1), FULL_TARGET);
        var content =
                row(Dataset.ADD_GB_BUILTADDRESS, 1L, "New")
                        + row(
                                Dataset.ADD_GB_BUILTADDRESS,
                                99L,
                                "End Of Life",
                                Map.of("versionavailabletodate", "2026-12-01 00:00:00"))
                                .split("\n")[1]
                        + "\n";
        var loads = List.of(load(Dataset.ADD_GB_BUILTADDRESS, content));
        var appender = captureStructuredLogs();
        try (Connection connection = uploadUser()) {
            assertEquals(CouApplier.Outcome.APPLIED, apply(connection, cou, loads, FULL_ID, FULL_TARGET));
        } finally {
            stopCapturingStructuredLogs(appender);
        }

        var warnings =
                appender.list.stream()
                        .filter(event -> "WARNING".equals(structuredField(event, "severity")))
                        .toList();
        assertEquals(2, warnings.size(), "expected one delete-shortfall and one new-already-present warning");
        assertEquals("1", structuredField(warnings.get(0), "expected"));
        assertEquals("0", structuredField(warnings.get(0), "deleted"));
        assertEquals("1", structuredField(warnings.get(1), "count"));
        try (Connection connection = admin()) {
            // Neither surprise changed the table's size: the carried-forward count stays at 1.
            assertRow(
                    connection,
                    "os_data.release_history",
                    "release_id = '" + cou.releaseId() + "'",
                    "(row_counts ->> 'add_gb_builtaddress')::int = 1");
            assertEquals(1, count(connection, "os_data.add_gb_builtaddress"));
        }
    }

    @Test
    void readersSeeNothingOfAReleaseUntilItCommits() throws Exception {
        seedFull(List.of(1L));
        var cou = cou("cou-atomic", LocalDate.of(2026, 12, 1), FULL_TARGET);
        var loads =
                List.of(
                        load(Dataset.ADD_GB_BUILTADDRESS, row(Dataset.ADD_GB_BUILTADDRESS, 2L, "New")),
                        load(Dataset.ADD_GB_ROYALMAILADDRESS, row(Dataset.ADD_GB_ROYALMAILADDRESS, 2L, "New")));

        var executor = Executors.newSingleThreadExecutor();
        try (Connection holder = admin()) {
            holder.setAutoCommit(false);
            try (Statement statement = holder.createStatement()) {
                // SHARE blocks the worker's final release_history INSERT, after its active-table writes.
                statement.execute("LOCK TABLE os_data.release_history IN SHARE MODE");
            }
            Connection worker = admin();
            var future = executor.submit(() -> apply(worker, cou, loads, FULL_ID, FULL_TARGET));
            awaitWorkerBlockedOnReleaseHistory();
            try (Connection reader = admin()) {
                assertEquals(0, count(reader, "os_data.add_gb_builtaddress", "uprn = 2"));
                assertEquals(0, count(reader, "os_data." + DatasetCatalog.table(Dataset.ADD_GB_ROYALMAILADDRESS).physical(),
                        "udprn = 2"));
                assertEquals(0, count(reader, "address_lookup.address_lookup", "udprn = 2"));
            }
            holder.commit();
            assertEquals(CouApplier.Outcome.APPLIED, future.get(60, TimeUnit.SECONDS));
            try (Connection reader = admin()) {
                assertEquals(1, count(reader, "os_data.add_gb_builtaddress", "uprn = 2"));
                assertEquals(1, count(reader, "address_lookup.address_lookup", "udprn = 2"));
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private static void awaitWorkerBlockedOnReleaseHistory() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try (Connection watcher = admin(); Statement statement = watcher.createStatement()) {
            while (System.nanoTime() < deadline) {
                try (ResultSet rows =
                        statement.executeQuery(
                                "SELECT count(*) FROM pg_locks WHERE NOT granted"
                                        + " AND relation = 'os_data.release_history'::regclass")) {
                    rows.next();
                    if (rows.getLong(1) > 0)
                        return;
                }
                Thread.onSpinWait();
            }
        }
        fail("the worker never reached its release_history insert");
    }

    private static String primaryKeyName(Connection connection) throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "SELECT conname FROM pg_constraint WHERE contype = 'p'"
                                + " AND conrelid = 'os_data.add_gb_builtaddress'::regclass");
                ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getString(1);
        }
    }

    private static CouApplier.Outcome apply(
            Connection connection, CouRelease cou, List<DatasetLoad> loads, String previous, LocalDate expected)
            throws Exception {
        return apply(connection, cou, loads, previous, expected, 500);
    }

    /**
     * Applies as production does: every dataset has a load (header-only when unchanged) and the
     * manifest's recordCount matches the rows each CSV holds.
     */
    private static CouApplier.Outcome apply(
            Connection connection,
            CouRelease cou,
            List<DatasetLoad> loads,
            String previous,
            LocalDate expected,
            int batchSize)
            throws Exception {
        var complete = allDatasets(loads);
        return new CouApplier(connection, batchSize)
                .apply(withRecordCounts(cou, complete, 0), complete, previous, expected);
    }

    private static List<DatasetLoad> allDatasets(List<DatasetLoad> loads) throws Exception {
        var byDataset = new EnumMap<Dataset, DatasetLoad>(Dataset.class);
        for (DatasetLoad load : loads)
            byDataset.put(load.dataset(), load);
        var complete = new ArrayList<DatasetLoad>();
        for (Dataset dataset : Dataset.values()) {
            DatasetLoad load = byDataset.get(dataset);
            complete.add(load != null ? load : load(dataset, DatasetCatalog.table(dataset).header() + "\n"));
        }
        return complete;
    }

    /** The release with each dataset's recordCount set to its CSV's rows plus {@code surplus}. */
    private static CouRelease withRecordCounts(CouRelease cou, List<DatasetLoad> loads, long surplus) {
        var summaries = new EnumMap<Dataset, OrderSummary>(Dataset.class);
        for (DatasetLoad load : loads) {
            OrderSummary summary = cou.manifest().summaries().get(load.dataset());
            summaries.put(
                    load.dataset(),
                    new OrderSummary(
                            summary.featureName(),
                            summary.crs(),
                            summary.schemaVersion(),
                            summary.validFromDate(),
                            summary.validToDate(),
                            load.rawRows() + (load.dataset() == Dataset.ADD_GB_BUILTADDRESS ? surplus : 0)));
        }
        var manifest = cou.manifest();
        return CouRelease.ready(
                cou.version(),
                new UploadManifest(
                        manifest.releaseId(),
                        manifest.target(),
                        manifest.dataPackageId(),
                        manifest.versionId(),
                        summaries),
                Map.of());
    }

    private static String firstVarcharColumn(Dataset dataset) {
        return columnsOf(dataset).stream()
                .filter(column -> column.type().startsWith("character varying("))
                // The reader validates changetype itself; any other text column reaches the table.
                .filter(column -> !column.name().equals("changetype"))
                .map(TableSchema.Column::name)
                .findFirst()
                .orElseThrow();
    }

    /** Seeds the FULL release: the keys in every active table plus the release_history row and its counts. */

    private static CouRelease cou(String releaseId, LocalDate target, LocalDate validFrom) {
        var summaries = new EnumMap<Dataset, OrderSummary>(Dataset.class);
        for (var dataset : Dataset.values()) {
            summaries.put(
                    dataset,
                    new OrderSummary(
                            dataset.datasetName().replace('_', '-'),
                            "http://www.opengis.net/def/crs/EPSG/0/27700",
                            schemaVersion(dataset),
                            validFrom,
                            target,
                            0));
        }
        // The manifest carries a UUID release id; the S3 version folder keeps the short name.
        var manifest =
                new UploadManifest(
                        UUID.nameUUIDFromBytes(
                                releaseId.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                        target,
                        PACKAGE_ID,
                        releaseId,
                        summaries);
        var version = new KeyLayout.PackageVersion(KeyLayout.Feed.DAILY_COU, PACKAGE_ID, releaseId);
        return CouRelease.ready(version, manifest, Map.of());
    }

    private static DatasetLoad load(Dataset dataset, String content) throws Exception {
        return new CouCsvReader(dataset, new AtomicLong(), 1_000_000)
                .read(stream(content), schemaVersion(dataset));
    }

}
