package uk.gov.companieshouse.addresslookup.dbmigrate.fullload;

import java.util.List;
import java.util.Set;
import uk.gov.companieshouse.addresslookup.dbmigrate.fullload.UnitId.Check;
import uk.gov.companieshouse.addresslookup.dbmigrate.fullload.UnitId.ImportDataset;
import uk.gov.companieshouse.addresslookup.dbmigrate.fullload.UnitId.ImportUnit;
import uk.gov.companieshouse.addresslookup.dbmigrate.fullload.UnitId.Prepare;

/**
 * The state of the import units, worked out from the database. The check only counts as done in the
 * run that executes it.
 */
record ImportState(FullLoadRelease release, List<String> datasets, Set<String> imported) {

    /** The release id, null until the prepare unit has run. */
    String releaseId() {
        return release == null ? null : release.releaseId();
    }

    UnitCounts counts() {
        int total = datasets.size() + 2;
        int done = (release == null ? 0 : 1) + (int) datasets.stream().filter(imported::contains).count();
        return new UnitCounts(done, total - done);
    }

    boolean allDatasetsImported() {
        return release != null && imported.containsAll(datasets);
    }

    ImportUnit next() {
        if (release == null)
            return new Prepare();
        return datasets.stream()
                .filter(d -> !imported.contains(d))
                .findFirst()
                .<ImportUnit>map(ImportDataset::new)
                .orElse(new Check());
    }
}
