package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One phase of the FULL load progress: the import units or the index units.
 *
 * @param next the next unit of the phase, or null when the phase is finished
 */
record FullLoadProgress(UnitCounts counts, UnitId next) {
    Map<String, Object> toMap() {
        var progress = new LinkedHashMap<String, Object>();
        progress.put("unitsDone", counts.done());
        progress.put("unitsRemaining", counts.remaining());
        progress.put("next", next == null ? null : next.wireName());
        return progress;
    }
}
