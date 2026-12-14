package uk.gov.companieshouse.addresslookup.dbmigrate.fullload;

import static uk.gov.companieshouse.addresslookup.dbmigrate.fullload.FullLoadStatus.COMPLETE;
import static uk.gov.companieshouse.addresslookup.dbmigrate.fullload.FullLoadStatus.IN_PROGRESS;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** The immutable result of one FULL load invocation; {@link #toMap()} is its API response. */
public final class FullLoadOutcome {
    private final FullLoadRequest request;
    private final FullLoadStatus status;
    private final String releaseId;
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
     * @param releaseId null until the prepare unit has run
     * @param unit the unit that ran, or for full-status the next one; null when none
     * @param counts null when the invocation stopped before counting the units
     * @param halt null unless the invocation halted
     * @param phases null except for full-status
     */
    private FullLoadOutcome(
            FullLoadRequest request,
            String releaseId,
            UnitId unit,
            UnitCounts counts,
            FullLoadHalt halt,
            Phases phases,
            long started) {
        this.request = request;
        this.status = statusOf(halt, counts);
        this.releaseId = releaseId;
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
    static FullLoadOutcome halted(FullLoadRequest request, String releaseId, FullLoadHalt halt, long started) {
        return new FullLoadOutcome(request, releaseId, null, null, halt, null, started);
    }

    /** The unit did not run, or failed and was rolled back; the counts are as before the invocation. */
    static FullLoadOutcome halted(
            FullLoadRequest request, String releaseId, UnitCounts counts, FullLoadHalt halt, long started) {
        return new FullLoadOutcome(request, releaseId, null, counts, halt, null, started);
    }

    /** {@code unit} ran, so it counts as done. */
    static FullLoadOutcome ran(
            FullLoadRequest request, String releaseId, UnitId unit, UnitCounts countsBefore, long started) {
        return new FullLoadOutcome(request, releaseId, unit, countsBefore.ran(), null, null, started);
    }

    /** Every unit of the phase had already run. */
    static FullLoadOutcome nothingLeft(FullLoadRequest request, String releaseId, UnitCounts counts, long started) {
        return new FullLoadOutcome(request, releaseId, null, counts, null, null, started);
    }

    /** The full-status report, naming the next unit of the first unfinished phase. */
    static FullLoadOutcome report(
            FullLoadRequest request,
            String releaseId,
            FullLoadProgress imports,
            FullLoadProgress indexes,
            long started) {
        UnitId next = imports.next() != null ? imports.next() : indexes.next();
        UnitCounts counts = imports.counts().plus(indexes.counts());
        return new FullLoadOutcome(request, releaseId, next, counts, null, new Phases(imports, indexes), started);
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
        var release = new LinkedHashMap<String, Object>();
        release.put("dataPackage", request.dataPackage());
        release.put("versionId", request.versionId());
        release.put("releaseId", releaseId);
        result.put("release", release);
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
