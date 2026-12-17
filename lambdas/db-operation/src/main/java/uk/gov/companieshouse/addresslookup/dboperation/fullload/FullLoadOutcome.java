package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import static uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadStatus.COMPLETE;
import static uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadStatus.IN_PROGRESS;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** The immutable result of one FULL load invocation; {@link #toMap()} is its API response. */
public final class FullLoadOutcome {
    private final FullLoadRequest request;
    private final FullLoadStatus status;
    /** The release as the database knows it; null until the prepare unit has run or nothing was found. */
    private final FullLoadRelease release;
    private final UnitId unit;
    private final UnitCounts counts;
    private final FullLoadHalt halt;
    private final Phases phases;
    private final long durationMillis;

    /** The progress of each phase, reported by full-status only. */
    private record Phases(FullLoadProgress imports, FullLoadProgress indexes) {}

    /**
     * The status follows from the halt when there is one; otherwise the load is COMPLETE when no unit
     * remains.
     *
     * @param release null until the prepare unit has run, or when full-status without IDs found no FULL
     * @param unit the unit that ran, or for full-status the next one; null when none
     * @param counts null when the invocation stopped before counting the units
     * @param halt null unless the invocation halted
     * @param phases null except for full-status
     */
    private FullLoadOutcome(
            FullLoadRequest request,
            FullLoadRelease release,
            UnitId unit,
            UnitCounts counts,
            FullLoadHalt halt,
            Phases phases,
            long started) {
        this.request = request;
        this.status = statusOf(halt, counts);
        this.release = release;
        this.unit = unit;
        this.counts = counts;
        this.halt = halt;
        this.phases = phases;
        this.durationMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
    }

    private static FullLoadStatus statusOf(FullLoadHalt halt, UnitCounts counts) {
        if (halt != null) {
            return halt.status();
        }
        return counts.remaining() == 0 ? COMPLETE : IN_PROGRESS;
    }

    /** The invocation stopped before counting the units, so the response reports no unit counts. */
    static FullLoadOutcome halted(FullLoadRequest request, FullLoadRelease release, FullLoadHalt halt, long started) {
        return new FullLoadOutcome(request, release, null, null, halt, null, started);
    }

    /** The unit did not run, or failed and was rolled back; the counts are as before the invocation. */
    static FullLoadOutcome halted(
            FullLoadRequest request, FullLoadRelease release, UnitCounts counts, FullLoadHalt halt, long started) {
        return new FullLoadOutcome(request, release, null, counts, halt, null, started);
    }

    /** {@code unit} ran, so it counts as done. */
    static FullLoadOutcome ran(
            FullLoadRequest request, FullLoadRelease release, UnitId unit, UnitCounts countsBefore, long started) {
        return new FullLoadOutcome(request, release, unit, countsBefore.ran(), null, null, started);
    }

    /** Every unit of the phase had already run. */
    static FullLoadOutcome nothingLeft(FullLoadRequest request, FullLoadRelease release, UnitCounts counts, long started) {
        return new FullLoadOutcome(request, release, null, counts, null, null, started);
    }

    /** The full-status report, naming the next unit of the first unfinished phase. */
    static FullLoadOutcome report(
            FullLoadRequest request,
            FullLoadRelease release,
            FullLoadProgress imports,
            FullLoadProgress indexes,
            long started) {
        UnitId next = imports.next() != null ? imports.next() : indexes.next();
        UnitCounts counts = imports.counts().plus(indexes.counts());
        return new FullLoadOutcome(request, release, next, counts, null, new Phases(imports, indexes), started);
    }

    public FullLoadStatus status() {
        return status;
    }

    /** The wire name of the unit that ran, or for full-status the next one. */
    public Optional<String> unit() {
        return Optional.ofNullable(unit).map(UnitId::wireName);
    }

    /** Why the invocation halted. */
    public Optional<String> reason() {
        return Optional.ofNullable(halt).map(h -> h.reason().name());
    }

    public long durationMillis() {
        return durationMillis;
    }

    public Map<String, Object> toMap() {
        var result = new LinkedHashMap<String, Object>();
        result.put("status", status.name());
        result.put("command", request.command().wireName());
        // The IDs the database resolved win over the request's, which full-status without IDs leaves out.
        var reported = new LinkedHashMap<String, Object>();
        reported.put("dataPackage", release != null ? release.dataPackage() : request.dataPackage());
        reported.put("versionId", release != null ? release.versionId() : request.versionId());
        reported.put("releaseId", release == null ? null : release.releaseId());
        reported.put("target", release == null ? null : release.target());
        result.put("release", reported);
        result.put("unit", unit().orElse(null));
        if (counts != null) {
            result.put("unitsDone", counts.done());
            result.put("unitsRemaining", counts.remaining());
        }
        if (phases != null) {
            result.put("import", phases.imports().toMap());
            result.put("indexes", phases.indexes().toMap());
        }
        if (halt != null) {
            result.put("reason", halt.reason().name());
            result.put("detail", halt.detail());
            if (!halt.keys().isEmpty())
                result.put("keys", halt.keys());
        }
        result.put("durationMs", durationMillis);
        return result;
    }
}
