package uk.gov.companieshouse.addresslookup.lambda.upload.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.amazonaws.services.lambda.runtime.Context;
import java.io.ByteArrayInputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.ssm.SsmClient;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.addresslookup.lambda.upload.UploadResult;
import uk.gov.companieshouse.addresslookup.lambda.upload.apply.CouApplier;
import uk.gov.companieshouse.addresslookup.lambda.upload.config.UploadDatabase;
import uk.gov.companieshouse.addresslookup.lambda.upload.config.UploadProperties;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.CouCsvReader;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.CouRejectedException;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.DatasetLoad;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.OrderSummary;

/**
 * One invocation's decisions: what the selector says becomes the result, a rejected release needs an
 * operator, and a database failure surfaces as an error with only its SQLState. The SQL and the CSV
 * parsing behind these branches are proved by UploadCouApplyIT and the reader tests.
 */
final class UploadServiceTest {
    private static final LocalDate D0 = LocalDate.of(2026, 11, 30);
    private static final LocalDate D1 = LocalDate.of(2026, 12, 1);

    private final UploadProperties properties =
            new UploadProperties("landing-bucket", "26088", "eu-west-2", "/address-lookup/upload/db", 500_000, 120, 500);
    private final S3Client s3 = mock(S3Client.class);
    private final SsmClient ssm = mock(SsmClient.class);
    private final Context context = mock(Context.class);
    private final Connection connection = mock(Connection.class);
    private final UploadDatabase database = mock(UploadDatabase.class);

    private MockedStatic<UploadDatabase> databases;
    private MockedStatic<Preconditions> preconditions;
    private MockedStatic<ReleaseJournal> journal;
    private MockedConstruction<LandingReader> readers;
    private MockedConstruction<CouCsvReader> csvReaders;
    private MockedConstruction<CouApplier> appliers;
    private LandingReader landingReader;
    private UploadService service;
    private CouApplier.Outcome outcome = CouApplier.Outcome.APPLIED;
    private RuntimeException applyThrows;

    @BeforeEach
    void setUp() throws Exception {
        when(context.getRemainingTimeInMillis()).thenReturn(600_000);
        when(context.getAwsRequestId()).thenReturn("req-1");
        when(database.connection()).thenReturn(connection);

        databases = mockStatic(UploadDatabase.class);
        databases.when(() -> UploadDatabase.open(any(), any())).thenReturn(database);
        preconditions = mockStatic(Preconditions.class);
        preconditions.when(() -> Preconditions.check(connection)).thenReturn(Optional.empty());
        journal = mockStatic(ReleaseJournal.class);
        journal
                .when(() -> ReleaseJournal.read(connection))
                .thenReturn(new ReleaseJournal.State(D0, "previous"));
        journal.when(() -> ReleaseJournal.applied(eq(connection), any())).thenReturn(Set.of());
        readers =
                mockConstruction(
                        LandingReader.class,
                        (mock, ctx) -> {
                            when(mock.discover(any())).thenReturn(List.of());
                            when(mock.openMainCsv(any(), any()))
                                    .thenReturn(new ByteArrayInputStream(new byte[0]));
                        });
        csvReaders =
                mockConstruction(
                        CouCsvReader.class,
                        (mock, ctx) -> when(mock.read(any(), any())).thenReturn(load(Dataset.ADD_GB_BUILTADDRESS)));
        appliers =
                mockConstruction(
                        CouApplier.class,
                        (mock, ctx) -> {
                            if (applyThrows != null)
                                when(mock.apply(any(), any(), any(), any())).thenThrow(applyThrows);
                            else
                                when(mock.apply(any(), any(), any(), any())).thenReturn(outcome);
                        });

        service = new UploadService(properties, s3, ssm);
        landingReader = readers.constructed().get(0);
    }

    @AfterEach
    void tearDown() {
        appliers.close();
        csvReaders.close();
        readers.close();
        journal.close();
        preconditions.close();
        databases.close();
    }

    @Test
    void waitsWhenTheTimeMarginLeavesNoRoomForAnotherPass() {
        when(context.getRemainingTimeInMillis()).thenReturn(0);

        var result = service.run(context);

        assertEquals(UploadResult.Status.WAITING, result.status());
        assertEquals(0, result.applied());
        assertEquals("insufficient time before the cut-off", result.detail());
    }

    @Test
    void nothingToDoWhenNothingHasLanded() {
        var result = service.run(context);

        assertEquals(UploadResult.Status.NOTHING_TO_DO, result.status());
    }

    @Test
    void aFailedPreconditionNeedsAttentionBeforeAnythingIsRead() {
        preconditions
                .when(() -> Preconditions.check(connection))
                .thenReturn(Optional.of(ReasonCode.NO_FULL_LOADED));

        var result = service.run(context);

        assertEquals(UploadResult.Status.NEEDS_ATTENTION, result.status());
        assertEquals(ReasonCode.NO_FULL_LOADED, result.reason());
        assertNull(result.dataset());
    }

    @Test
    void waitsForTheEarliestNotReadyReleaseWithoutSkippingAhead() {
        when(landingReader.discover(D0)).thenReturn(List.of(release(D1, D0, false)));

        var result = service.run(context);

        assertEquals(UploadResult.Status.WAITING, result.status());
        assertEquals("not ready", result.detail());
    }

    @Test
    void aContinuityGapNeedsAttention() {
        when(landingReader.discover(D0)).thenReturn(List.of(release(D1, LocalDate.of(2026, 11, 25), true)));

        var result = service.run(context);

        assertEquals(UploadResult.Status.NEEDS_ATTENTION, result.status());
        assertEquals(ReasonCode.COU_CONTINUITY_GAP, result.reason());
    }

    @Test
    @SuppressWarnings("unchecked")
    void appliesTheReleaseAndThenReportsWhatItDid() throws Exception {
        var cou = release(D1, D0, true);
        when(landingReader.discover(D0)).thenReturn(List.of(cou)).thenReturn(List.of());

        var result = service.run(context);

        assertEquals(UploadResult.Status.APPLIED, result.status());
        assertEquals(1, result.applied());
        var loads = ArgumentCaptor.forClass(List.class);
        verify(appliers.constructed().get(0))
                .apply(eq(cou), loads.capture(), eq("previous"), eq(D0));
        assertEquals(Dataset.values().length, loads.getValue().size());
    }

    @Test
    void reportsWaitingWhenTheChainMovedDuringTheApply() {
        outcome = CouApplier.Outcome.STALE;
        when(landingReader.discover(D0)).thenReturn(List.of(release(D1, D0, true)));

        var result = service.run(context);

        assertEquals(UploadResult.Status.WAITING, result.status());
        assertEquals("the release chain moved during the apply", result.detail());
    }

    @Test
    void reportsWaitingWhenTheReleaseLockIsBusy() {
        outcome = CouApplier.Outcome.BUSY;
        when(landingReader.discover(D0)).thenReturn(List.of(release(D1, D0, true)));

        var result = service.run(context);

        assertEquals(UploadResult.Status.WAITING, result.status());
        assertEquals("the release lock is held or a FULL load is in progress", result.detail());
    }

    @Test
    void aFullLoadInProgressWaitsWithoutRaisingTheKeyPrecondition() {
        preconditions.when(() -> Preconditions.fullLoadInProgress(connection)).thenReturn(true);

        var result = service.run(context);

        assertEquals(UploadResult.Status.WAITING, result.status());
        assertEquals("a FULL load is in progress", result.detail());
        preconditions.verify(() -> Preconditions.check(connection), never());
    }

    @Test
    @SuppressWarnings("unchecked")
    void anAlreadyAppliedReleaseIsLookedUpByIdAndNotAppliedAgain() {
        var cou = release(D1, D0, true);
        when(landingReader.discover(D0)).thenReturn(List.of(cou));
        journal.when(() -> ReleaseJournal.applied(eq(connection), any())).thenReturn(Set.of(cou.releaseId()));

        var result = service.run(context);

        assertEquals(UploadResult.Status.NOTHING_TO_DO, result.status());
        var ids = ArgumentCaptor.forClass(List.class);
        journal.verify(() -> ReleaseJournal.applied(eq(connection), ids.capture()));
        assertEquals(List.of(cou.releaseId()), ids.getValue());
    }

    @Test
    void aRejectedVersionThatLandedBeforeTheLastAppliedReleaseIsIgnored() {
        var landed = Instant.parse("2026-12-01T06:00:00Z");
        var last = release(D0, D0, false).withLandedAt(landed);
        var older =
                CouRelease.rejected(
                        new KeyLayout.PackageVersion(KeyLayout.Feed.DAILY_COU, "26088", "v0"), "not a COU")
                        .withLandedAt(landed.minusSeconds(60));
        journal
                .when(() -> ReleaseJournal.read(connection))
                .thenReturn(new ReleaseJournal.State(D0, last.releaseId()));
        when(landingReader.discover(D0)).thenReturn(List.of(older, last));

        var result = service.run(context);

        assertEquals(UploadResult.Status.NOTHING_TO_DO, result.status());
    }

    @Test
    void aRejectedReleaseNeedsAttentionWithItsDataset() {
        applyThrows =
                new CouRejectedException(
                        ReasonCode.INVALID_COU, Dataset.ADD_GB_BUILTADDRESS, "row 3 unparsable");
        when(landingReader.discover(D0)).thenReturn(List.of(release(D1, D0, true)));

        var result = service.run(context);

        assertEquals(UploadResult.Status.NEEDS_ATTENTION, result.status());
        assertEquals(ReasonCode.INVALID_COU, result.reason());
        assertEquals(Dataset.ADD_GB_BUILTADDRESS.datasetName(), result.dataset());
    }

    @Test
    void aDatabaseFailureSurfacesAsAnErrorCarryingOnlyTheSqlState() throws Exception {
        when(database.connection()).thenThrow(new SQLException("host=db.internal port=5432", "08006"));

        var e = assertThrows(IllegalStateException.class, () -> service.run(context));

        assertEquals("Upload database failure (SQLState 08006)", e.getMessage());
        assertFalse(e.getMessage().contains("db.internal"), "connection details must not leak");
    }

    private static DatasetLoad load(Dataset dataset) {
        return new DatasetLoad(dataset, DatasetLoad.mainFileName(dataset), 0, new LinkedHashMap<>());
    }

    private static CouRelease release(LocalDate target, LocalDate validFrom, boolean ready) {
        var summaries = new EnumMap<Dataset, OrderSummary>(Dataset.class);
        for (var dataset : Dataset.values()) {
            summaries.put(
                    dataset,
                    new OrderSummary(
                            dataset.datasetName().replace('_', '-'),
                            "http://www.opengis.net/def/crs/EPSG/0/27700",
                            "1.0",
                            validFrom,
                            target,
                            0));
        }
        var releaseId = UUID.randomUUID();
        var manifest = new UploadManifest(releaseId, target, "26088", releaseId.toString(), summaries);
        var version = new KeyLayout.PackageVersion(KeyLayout.Feed.DAILY_COU, "26088", releaseId.toString());
        return ready
                ? CouRelease.ready(version, manifest, Map.of())
                : CouRelease.notReady(version, manifest, "not ready");
    }
}
