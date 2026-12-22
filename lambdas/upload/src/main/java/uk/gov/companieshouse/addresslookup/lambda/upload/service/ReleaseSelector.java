package uk.gov.companieshouse.addresslookup.lambda.upload.service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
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
 * release continues the chain, and otherwise makes Upload wait (or need attention, if invalid). It
 * holds back a continuity gap for at most a day after it landed.
 * Among copies of the same target, a ready one is taken first, so a blocked copy cannot stall it.
 */
public final class ReleaseSelector {
    /**
     * COUs are daily, so a version still not readable after a day needs an operator. NOT IN THE SPEC
     * YET: agreed on 2026-12-22, after the ALS-155 spec was written.
     */
    private static final Duration UNREADABLE_WAIT = Duration.ofHours(24);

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
     * @param now the time a version that is not readable yet is aged against
     */
    public static Decision select(
            List<CouRelease> candidates, LocalDate lastAppliedTarget, Set<String> appliedReleaseIds, Instant now) {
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
        // missing link may be a version whose manifest is not readable yet, so a gap defers to it for
        // a limited time: an abandoned directory must not hide the gap for good.
        List<CouRelease> possibleLinks =
                unknown.stream()
                        .filter(release -> release.rejected()
                                || release.landedAt() == null
                                || release.landedAt().isAfter(now.minus(UNREADABLE_WAIT)))
                        .toList();
        for (var entry : earliest.manifest().summaries().entrySet()) {
            OrderSummary summary = entry.getValue();
            if (!lastAppliedTarget.equals(summary.validFromDate()))
                return possibleLinks.isEmpty()
                        ? new Decision.NeedsAttention(
                                ReasonCode.COU_CONTINUITY_GAP,
                                entry.getKey(),
                                "validFromDate " + summary.validFromDate() + ", last applied target "
                                        + lastAppliedTarget)
                        : blockedBy(possibleLinks);
        }
        if (!earliest.ready())
            return new Decision.Wait(earliest.notReadyDetail());
        return new Decision.Apply(earliest);
    }

    /**
     * Drops versions without a manifest that landed before the last applied release did. Discovery
     * downloads COUs one at a time in target order, so such a directory holds an older release and
     * cannot be the next link. One that landed later may be the next link, even if it landed before
     * the last apply ran. Every version is kept when the last applied release is not a dated candidate
     * (after a FULL, for example), so the selector waits rather than miss a link.
     *
     * @param lastAppliedReleaseId the release_id at the tail of release_history, or null when none
     */
    public static List<CouRelease> withoutStale(List<CouRelease> candidates, String lastAppliedReleaseId) {
        Instant lastAppliedLanded =
                candidates.stream()
                        .filter(CouRelease::hasManifest)
                        .filter(release -> release.releaseId().equals(lastAppliedReleaseId))
                        .map(CouRelease::landedAt)
                        .filter(Objects::nonNull)
                        .min(Comparator.naturalOrder())
                        .orElse(null);
        if (lastAppliedLanded == null)
            return candidates;
        return candidates.stream()
                .filter(release -> release.hasManifest()
                        || release.landedAt() == null
                        || !release.landedAt().isBefore(lastAppliedLanded))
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
