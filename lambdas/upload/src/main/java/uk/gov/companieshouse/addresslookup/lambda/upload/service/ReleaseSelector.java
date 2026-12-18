package uk.gov.companieshouse.addresslookup.lambda.upload.service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.OrderSummary;

/**
 * Pure selection over the Landing candidates and the release_history tail. Upload's position is
 * release_history, not a cursor: the next COU is the earliest target after the last applied target
 * whose datasets all continue it. Targets at or before the last applied one are ignored (and
 * already-applied releases are skipped, so a re-run is harmless). The earliest later candidate that
 * is not ready makes Upload wait; it is never skipped ahead of. A version whose manifest is not
 * readable yet (or is invalid) has no known target, so it is ignored when the earliest known
 * release continues the chain, and otherwise makes Upload wait (or need attention, if invalid).
 * Among copies of the same target, a ready one is taken first, so a blocked copy cannot stall it.
 */
public final class ReleaseSelector {
    private ReleaseSelector() {}

    public sealed interface Decision {
        record Apply(CouRelease release) implements Decision {}

        record Wait(String detail) implements Decision {}

        record NeedsAttention(ReasonCode reason, Dataset dataset, String detail) implements Decision {}

        record NothingToDo() implements Decision {}
    }

    /**
     * @param lastAppliedTarget the target of the most recent applied release; never null once a
     *     FULL has been applied (Preconditions rejects an empty release_history first)
     * @param appliedReleaseIds the candidates already recorded in release_history, for idempotency
     */
    public static Decision select(
            List<CouRelease> candidates, LocalDate lastAppliedTarget, Set<String> appliedReleaseIds) {
        List<CouRelease> unknown = candidates.stream().filter(release -> !release.hasManifest()).toList();
        List<CouRelease> later =
                candidates.stream()
                        .filter(CouRelease::hasManifest)
                        .filter(release -> release.manifest().target().isAfter(lastAppliedTarget))
                        .filter(release -> !appliedReleaseIds.contains(release.releaseId()))
                        .sorted(
                                Comparator.comparing((CouRelease r) -> r.manifest().target())
                                        .thenComparing(r -> !r.ready())
                                        .thenComparing(CouRelease::releaseId))
                        .toList();
        if (later.isEmpty())
            return unknown.isEmpty() ? new Decision.NothingToDo() : blockedBy(unknown);

        CouRelease earliest = later.getFirst();
        // Continuity: every dataset must start exactly where the last applied release ended. The
        // missing link may be a version whose manifest is not readable yet, so a gap defers to it.
        for (var entry : earliest.manifest().summaries().entrySet()) {
            OrderSummary summary = entry.getValue();
            if (!lastAppliedTarget.equals(summary.validFromDate()))
                return unknown.isEmpty()
                        ? new Decision.NeedsAttention(
                                ReasonCode.COU_CONTINUITY_GAP,
                                entry.getKey(),
                                "validFromDate " + summary.validFromDate() + ", last applied target "
                                        + lastAppliedTarget)
                        : blockedBy(unknown);
        }
        if (!earliest.ready())
            return new Decision.Wait(earliest.notReadyDetail());
        return new Decision.Apply(earliest);
    }

    /**
     * Drops versions without a manifest whose directory has not changed since the last apply. Such a
     * directory cannot hold the next link: had it continued the chain, that apply could not have
     * passed the continuity check. Without either time the version is kept, so the selector waits.
     *
     * @param lastAppliedAt the latest applied_at in release_history, or null when none
     */
    public static List<CouRelease> withoutStale(List<CouRelease> candidates, Instant lastAppliedAt) {
        return candidates.stream()
                .filter(release -> release.hasManifest()
                        || lastAppliedAt == null
                        || release.lastModified() == null
                        || release.lastModified().isAfter(lastAppliedAt))
                .toList();
    }

    /** An invalid manifest needs an operator; one not readable yet is waited for. */
    private static Decision blockedBy(List<CouRelease> unknown) {
        for (CouRelease release : unknown) {
            if (release.rejected())
                return new Decision.NeedsAttention(ReasonCode.INVALID_COU, null, describe(release));
        }
        return new Decision.Wait(describe(unknown.getFirst()));
    }

    private static String describe(CouRelease release) {
        return release.version().versionId() + ": " + release.notReadyDetail();
    }
}
