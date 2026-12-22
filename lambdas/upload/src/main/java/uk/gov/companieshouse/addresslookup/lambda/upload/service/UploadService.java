package uk.gov.companieshouse.addresslookup.lambda.upload.service;

import com.amazonaws.services.lambda.runtime.Context;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.ssm.SsmClient;
import uk.gov.companieshouse.addresslookup.lambda.upload.PeakMemory;
import uk.gov.companieshouse.addresslookup.lambda.upload.UploadResult;
import uk.gov.companieshouse.addresslookup.lambda.upload.apply.CouApplier;
import uk.gov.companieshouse.addresslookup.lambda.upload.config.UploadDatabase;
import uk.gov.companieshouse.addresslookup.lambda.upload.config.UploadProperties;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.CouCsvReader;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.CouRejectedException;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.DatasetLoad;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;
import uk.gov.companieshouse.release.model.Dataset;

/**
 * One invocation: select, read and apply COUs while time remains. Each release is applied in its
 * own transaction; the loop stops at the first release that cannot be applied now (not ready, stale,
 * incomplete, such as a CSV whose row count differs from its manifest, or rejected) and reports why.
 * Unexpected errors propagate so the Lambda error metric fires; retries are 0 and the next run
 * restarts from release_history.
 */
public class UploadService {
    private static final Logger LOG = LoggerFactory.getLogger(UploadService.class.getName());
    private static final String FULL_LOAD_IN_PROGRESS = "a FULL load is in progress";
    private static final String RELEASE_LOCK_BUSY = "the release lock is held or a FULL load is in progress";

    private final UploadProperties properties;
    private final LandingReader reader;
    private final SsmClient ssm;

    public UploadService(UploadProperties properties, S3Client s3, SsmClient ssm) {
        this.properties = properties;
        this.reader = new LandingReader(s3, properties);
        this.ssm = ssm;
    }

    /**
     * Applies releases until none is ready or the time margin is reached.
     *
     * @return the outcome to log; an unexpected failure is thrown instead, so the Lambda errors
     */
    public UploadResult run(Context context) {
        long start = System.currentTimeMillis();
        int applied = 0;
        try (UploadDatabase database = UploadDatabase.open(ssm, properties.dbParameter())) {
            while (context.getRemainingTimeInMillis() > properties.timeMarginSeconds() * 1000) {
                Optional<UploadResult> stop = runOnce(database, start, applied);
                if (stop.isPresent())
                    return stop.get();
                applied++;
                logRelease(context);
            }
            return applied > 0
                    ? UploadResult.applied(applied, elapsed(start))
                    : UploadResult.waiting(applied, "insufficient time before the cut-off", elapsed(start));
        } catch (CouRejectedException e) {
            return UploadResult.needsAttention(
                    applied, e.reasonCode(), datasetName(e.dataset()), e.getMessage(), elapsed(start));
        } catch (SQLException e) {
            // The driver message can include connection details, so only the SQLState is kept here; the
            // cause omits the server's row Detail (logServerErrorDetail=false in UploadDatabase).
            throw new IllegalStateException("Upload database failure (SQLState " + e.getSQLState() + ")", e);
        }
    }

    /** One select-read-apply pass; empty when a release was applied and the loop should continue. */
    private Optional<UploadResult> runOnce(UploadDatabase database, long start, int applied)
            throws SQLException, CouRejectedException {
        try (Connection connection = database.connection()) {
            // Checked first: a FULL load drops the table keys, which must not raise ACTIVE_KEYS_MISSING.
            if (Preconditions.fullLoadInProgress(connection))
                return Optional.of(UploadResult.waiting(applied, FULL_LOAD_IN_PROGRESS, elapsed(start)));
            Optional<ReasonCode> precondition = Preconditions.check(connection);
            if (precondition.isPresent())
                return Optional.of(
                        UploadResult.needsAttention(applied, precondition.get(), null, null, elapsed(start)));
            ReleaseJournal.State state = ReleaseJournal.read(connection);
            List<CouRelease> candidates =
                    ReleaseSelector.withoutStale(
                            reader.discover(state.lastAppliedTarget()), state.lastAppliedReleaseId());
            Set<String> appliedIds =
                    ReleaseJournal.applied(
                            connection,
                            candidates.stream().filter(CouRelease::hasManifest).map(CouRelease::releaseId).toList());
            var decision = ReleaseSelector.select(candidates, state.lastAppliedTarget(), appliedIds, Instant.now());
            return switch (decision) {
                case ReleaseSelector.Decision.NothingToDo() ->
                    Optional.of(
                            applied > 0
                                    ? UploadResult.applied(applied, elapsed(start))
                                    : UploadResult.nothingToDo(elapsed(start)));
                case ReleaseSelector.Decision.Wait(String detail) ->
                    Optional.of(UploadResult.waiting(applied, detail, elapsed(start)));
                case ReleaseSelector.Decision.NeedsAttention(ReasonCode reason, Dataset dataset, String detail) ->
                    Optional.of(
                            UploadResult.needsAttention(
                                    applied,
                                    reason,
                                    datasetName(dataset),
                                    detail,
                                    elapsed(start)));
                case ReleaseSelector.Decision.Apply(CouRelease release) ->
                    applyRelease(connection, release, state, start, applied);
            };
        }
    }

    private Optional<UploadResult> applyRelease(
            Connection connection, CouRelease release, ReleaseJournal.State state, long start, int applied)
            throws SQLException, CouRejectedException {
        List<DatasetLoad> loads = readLoads(release);
        var applier = new CouApplier(connection, properties.jdbcBatchSize());
        CouApplier.Outcome outcome =
                applier.apply(release, loads, state.lastAppliedReleaseId(), state.lastAppliedTarget());
        return switch (outcome) {
            case APPLIED -> Optional.empty();
            case STALE ->
                Optional.of(
                        UploadResult.waiting(
                                applied, "the release chain moved during the apply", elapsed(start)));
            case BUSY -> Optional.of(UploadResult.waiting(applied, RELEASE_LOCK_BUSY, elapsed(start)));
        };
    }

    private List<DatasetLoad> readLoads(CouRelease release) throws CouRejectedException {
        var collapsedTotal = new AtomicLong();
        var loads = new ArrayList<DatasetLoad>();
        for (Dataset dataset : Dataset.values()) {
            var csvReader = new CouCsvReader(dataset, collapsedTotal, properties.maxRows());
            try (var csv = reader.openMainCsv(release, dataset)) {
                loads.add(
                        csvReader.read(csv, release.manifest().summaries().get(dataset).schemaVersion()));
            } catch (IOException e) {
                throw new IllegalStateException("Cannot read COU CSV for " + dataset.datasetName(), e);
            }
        }
        return loads;
    }

    private void logRelease(Context context) {
        LOG.info(
                "upload release applied",
                Map.of(
                        "request_id", String.valueOf(context.getAwsRequestId()),
                        "peakHeapMb", String.valueOf(PeakMemory.peakHeapMb())));
    }

    private static String datasetName(Dataset dataset) {
        return dataset == null ? null : dataset.datasetName();
    }

    private static long elapsed(long start) {
        return System.currentTimeMillis() - start;
    }
}
