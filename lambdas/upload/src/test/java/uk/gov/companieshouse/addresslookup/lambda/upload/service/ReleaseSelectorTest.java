package uk.gov.companieshouse.addresslookup.lambda.upload.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.OrderSummary;

final class ReleaseSelectorTest {
    private static final LocalDate D0 = LocalDate.of(2026, 11, 30);
    private static final LocalDate D1 = LocalDate.of(2026, 12, 1);
    private static final LocalDate D2 = LocalDate.of(2026, 12, 2);
    private static final Instant LANDED_AT = Instant.parse("2026-12-01T06:00:00Z");
    private static final Instant NOW = LANDED_AT.plusSeconds(3600);

    @Test
    void appliesEarliestLaterTarget() {
        var later = release(D2, D1, true);
        var earlier = release(D1, D0, true);
        var decision = ReleaseSelector.select(List.of(later, earlier), D0, Set.of(), NOW);
        var apply = assertInstanceOf(ReleaseSelector.Decision.Apply.class, decision);
        assertEquals(earlier.releaseId(), apply.release().releaseId());
    }

    @Test
    void ignoresTargetsAtOrBeforeLastApplied() {
        var sameDay = release(D0, D0, true);
        var older = release(LocalDate.of(2026, 11, 1), D0, true);
        var decision = ReleaseSelector.select(List.of(sameDay, older), D0, Set.of(), NOW);
        assertInstanceOf(ReleaseSelector.Decision.NothingToDo.class, decision);
    }

    @Test
    void skipsAlreadyAppliedReleases() {
        var applied = release(D1, D0, true);
        var next = release(D2, D1, true);
        var decision = ReleaseSelector.select(List.of(applied, next), D1, Set.of(applied.releaseId()), NOW);
        var apply = assertInstanceOf(ReleaseSelector.Decision.Apply.class, decision);
        assertEquals(next.releaseId(), apply.release().releaseId());
    }

    @Test
    void continuityGapNeedsAttention() {
        // validFromDate does not continue the last applied target.
        var gapped = release(D1, LocalDate.of(2026, 11, 25), true);
        var decision = ReleaseSelector.select(List.of(gapped), D0, Set.of(), NOW);
        var attention = assertInstanceOf(ReleaseSelector.Decision.NeedsAttention.class, decision);
        assertEquals(ReasonCode.COU_CONTINUITY_GAP, attention.reason());
    }

    @Test
    void earliestNotReadyMakesUploadWaitWithoutSkippingAhead() {
        var blocked = release(D1, D0, false);
        var ready = release(D2, D1, true);
        var decision = ReleaseSelector.select(List.of(blocked, ready), D0, Set.of(), NOW);
        var wait = assertInstanceOf(ReleaseSelector.Decision.Wait.class, decision);
        assertEquals("not ready", wait.detail());
    }

    @Test
    void versionWithoutManifestWaitsInsteadOfFailing() {
        var unpacking = CouRelease.notReady(version("v9"), null, "unpack incomplete");
        var decision = ReleaseSelector.select(List.of(unpacking), D0, Set.of(), NOW);
        var wait = assertInstanceOf(ReleaseSelector.Decision.Wait.class, decision);
        assertEquals("v9: unpack incomplete", wait.detail());
    }

    @Test
    void versionWithoutManifestWaitsInsteadOfReportingAGap() {
        // The missing link may be the version still unpacking, so a gap is not yet an operator issue.
        var unpacking = CouRelease.notReady(version("v1"), null, "unpack incomplete");
        var next = release(D2, D1, true);
        var decision = ReleaseSelector.select(List.of(unpacking, next), D0, Set.of(), NOW);
        assertInstanceOf(ReleaseSelector.Decision.Wait.class, decision);
    }

    @Test
    void versionWithoutManifestDoesNotBlockTheNextRelease() {
        var abandoned = CouRelease.notReady(version("v0"), null, "unpack incomplete");
        var invalid = CouRelease.rejected(version("v8"), "manifest: not a COU");
        var next = release(D1, D0, true);
        var decision = ReleaseSelector.select(List.of(abandoned, invalid, next), D0, Set.of(), NOW);
        var apply = assertInstanceOf(ReleaseSelector.Decision.Apply.class, decision);
        assertEquals(next.releaseId(), apply.release().releaseId());
    }

    @Test
    void rejectedManifestNeedsAttentionWhenNothingElseAppies() {
        var invalid = CouRelease.rejected(version("v8"), "manifest: not a COU");
        var decision = ReleaseSelector.select(List.of(invalid), D0, Set.of(), NOW);
        var attention = assertInstanceOf(ReleaseSelector.Decision.NeedsAttention.class, decision);
        assertEquals(ReasonCode.INVALID_COU, attention.reason());
        assertEquals("v8: manifest: not a COU", attention.detail());
    }

    @Test
    void unknownVersionLandedBeforeTheLastAppliedReleaseIsIgnored() {
        var applied = release(D1, D0, true).withLandedAt(LANDED_AT);
        var stale = CouRelease.notReady(version("v0"), null, "unpack incomplete")
                .withLandedAt(LANDED_AT.minusSeconds(60));
        var sameTime = CouRelease.notReady(version("v7"), null, "unpack incomplete").withLandedAt(LANDED_AT);
        var fresh = CouRelease.notReady(version("v9"), null, "unpack incomplete")
                .withLandedAt(LANDED_AT.plusSeconds(60));
        var undated = CouRelease.notReady(version("v8"), null, "manifest missing");
        var olderKnown = release(D0, D0, true).withLandedAt(LANDED_AT.minusSeconds(60));

        var kept =
                ReleaseSelector.withoutStale(
                        List.of(applied, stale, sameTime, fresh, undated, olderKnown), applied.releaseId());

        assertEquals(List.of(applied, sameTime, fresh, undated, olderKnown), kept);
    }

    @Test
    void staleRejectedManifestNoLongerNeedsAttention() {
        var applied = release(D1, D0, true).withLandedAt(LANDED_AT);
        var stale = CouRelease.rejected(version("v8"), "manifest: not a COU")
                .withLandedAt(LANDED_AT.minusSeconds(1));
        assertInstanceOf(ReleaseSelector.Decision.NothingToDo.class, decideAfter(applied, stale));
    }

    @Test
    void invalidNextReleaseThatLandedBeforeTheLastApplyRanNeedsAttention() {
        // Both landed before one run, which applied the first: the second is still the next link.
        var applied = release(D1, D0, true).withLandedAt(LANDED_AT);
        var invalidNext = CouRelease.rejected(version("v2"), "manifest: not a COU")
                .withLandedAt(LANDED_AT.plusSeconds(60));
        var attention =
                assertInstanceOf(
                        ReleaseSelector.Decision.NeedsAttention.class, decideAfter(applied, invalidNext));
        assertEquals(ReasonCode.INVALID_COU, attention.reason());
    }

    @Test
    void pendingNextReleaseWaitsInsteadOfReportingAGapToTheOneAfter() {
        var applied = release(D1, D0, true).withLandedAt(LANDED_AT);
        var pending = CouRelease.notReady(version("v2"), null, "manifest not certified")
                .withLandedAt(LANDED_AT.plusSeconds(60));
        var afterPending = release(D2.plusDays(1), D2, true).withLandedAt(LANDED_AT.plusSeconds(120));
        assertInstanceOf(ReleaseSelector.Decision.Wait.class, decideAfter(applied, pending, afterPending));
    }

    @Test
    void everyUnknownVersionCountsWhenTheLastAppliedReleaseCannotBeDated() {
        var unknown = CouRelease.notReady(version("v9"), null, "unpack incomplete")
                .withLandedAt(LANDED_AT.minusSeconds(60));
        var undatedApplied = release(D1, D0, true);

        // The last applied release was a FULL, so it is not a COU candidate.
        assertEquals(List.of(unknown), ReleaseSelector.withoutStale(List.of(unknown), uuid()));
        assertEquals(
                List.of(undatedApplied, unknown),
                ReleaseSelector.withoutStale(List.of(undatedApplied, unknown), undatedApplied.releaseId()));
    }

    @Test
    void unreadableVersionStopsHidingAGapOnceItIsADayOld() {
        // After a FULL nothing dates the directory, so only its age tells an orphan from the next link.
        var gapped = release(D2, D1, true);
        var dayOld = CouRelease.notReady(version("v0"), null, "manifest missing")
                .withLandedAt(NOW.minus(Duration.ofHours(24)));
        var newer = dayOld.withLandedAt(NOW.minus(Duration.ofHours(24)).plusSeconds(1));

        var decision = ReleaseSelector.select(List.of(dayOld, gapped), D0, Set.of(), NOW);
        var attention = assertInstanceOf(ReleaseSelector.Decision.NeedsAttention.class, decision);
        assertEquals(ReasonCode.COU_CONTINUITY_GAP, attention.reason());

        var waiting = ReleaseSelector.select(List.of(dayOld, newer, gapped), D0, Set.of(), NOW);
        assertInstanceOf(ReleaseSelector.Decision.Wait.class, waiting);
    }

    @Test
    void anOldInvalidManifestIsStillNamedAsTheCauseOfAGap() {
        var invalid = CouRelease.rejected(version("v8"), "manifest: not a COU")
                .withLandedAt(NOW.minus(Duration.ofDays(3)));
        var decision = ReleaseSelector.select(List.of(invalid, release(D2, D1, true)), D0, Set.of(), NOW);
        var attention = assertInstanceOf(ReleaseSelector.Decision.NeedsAttention.class, decision);
        assertEquals(ReasonCode.INVALID_COU, attention.reason());
    }

    @Test
    void sameTargetPrefersAReadyRelease() {
        // The copy that sorts first by releaseId is blocked (for example a threat-tagged CSV).
        var blocked = releaseWith(minOf(), D1, D0, false);
        var clean = release(D1, D0, true);
        var decision = ReleaseSelector.select(List.of(blocked, clean), D0, Set.of(), NOW);
        var apply = assertInstanceOf(ReleaseSelector.Decision.Apply.class, decision);
        assertEquals(clean.releaseId(), apply.release().releaseId());
    }

    @Test
    void ordersSameTargetByReleaseId() {
        var b = uuid();
        var a = minOf();
        var releaseA = releaseWith(a, D1, D0, true);
        var releaseB = releaseWith(b, D1, D0, true);
        var decision = ReleaseSelector.select(List.of(releaseB, releaseA), D0, Set.of(), NOW);
        var apply = assertInstanceOf(ReleaseSelector.Decision.Apply.class, decision);
        assertEquals(a, apply.release().releaseId());
    }

    @Test
    void nothingLandedIsNothingToDo() {
        var decision = ReleaseSelector.select(List.of(), D0, Set.of(), NOW);
        assertInstanceOf(ReleaseSelector.Decision.NothingToDo.class, decision);
    }

    /** The decision once {@code applied} is the last applied release, with {@code others} also landed. */
    private static ReleaseSelector.Decision decideAfter(CouRelease applied, CouRelease... others) {
        var landed = new ArrayList<>(List.of(others));
        landed.add(applied);
        var candidates = ReleaseSelector.withoutStale(landed, applied.releaseId());
        return ReleaseSelector.select(candidates, applied.manifest().target(), Set.of(applied.releaseId()), NOW);
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }

    /** A UUID that sorts before any random one, for the ordering test. */
    private static String minOf() {
        return "00000000-0000-0000-0000-000000000000";
    }

    private static KeyLayout.PackageVersion version(String versionId) {
        return new KeyLayout.PackageVersion(KeyLayout.Feed.DAILY_COU, "26088", versionId);
    }

    private static CouRelease release(LocalDate target, LocalDate validFrom, boolean ready) {
        return releaseWith(uuid(), target, validFrom, ready);
    }

    private static CouRelease releaseWith(
            String releaseId, LocalDate target, LocalDate validFrom, boolean ready) {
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
        var manifest =
                new UploadManifest(
                        UUID.fromString(releaseId), target, "26088", releaseId, summaries);
        var version = new KeyLayout.PackageVersion(KeyLayout.Feed.DAILY_COU, "26088", releaseId);
        return ready
                ? CouRelease.ready(version, manifest, Map.of())
                : CouRelease.notReady(version, manifest, "not ready");
    }
}
