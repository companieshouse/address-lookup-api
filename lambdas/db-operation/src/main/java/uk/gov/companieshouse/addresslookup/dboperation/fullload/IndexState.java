package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadDatabase.Unit;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.UnitId.BuildIndex;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.UnitId.IndexUnit;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.UnitId.RecordRelease;

/** The state of the index units, worked out from the database. */
record IndexState(List<String> names, Set<String> existing, boolean recorded) {

    UnitCounts counts() {
        int total = names.size() + 1;
        int done = (int) names.stream().filter(existing::contains).count() + (recorded ? 1 : 0);
        return new UnitCounts(done, total - done);
    }

    /** Empty when every index exists and the release is recorded. */
    Optional<IndexUnit> next() {
        Optional<IndexUnit> build = names.stream().filter(n -> !existing.contains(n)).findFirst().map(BuildIndex::new);
        return build.or(() -> recorded ? Optional.empty() : Optional.of(new RecordRelease()));
    }

    /** The {@code os_ingest} procedure call for {@code unit}: one index build, or recording the release. */
    static Unit callFor(IndexUnit unit, String releaseId) {
        return switch (unit) {
            case BuildIndex(String index) -> new Unit("full_build_index", List.of(releaseId, index));
            case RecordRelease _ -> new Unit("full_record_release", List.of(releaseId));
        };
    }
}
