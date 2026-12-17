package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import java.util.List;
import java.util.Optional;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadDatabase.Unit;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.UnitId.Check;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.UnitId.ImportDataset;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.UnitId.ImportUnit;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.UnitId.Prepare;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.release.model.Dataset;

/** Builds the {@code os_ingest} procedure call for one import unit, and its Landing CSV key. */
final class ImportUnitPlanner {
    private final FullLoadConfig config;

    ImportUnitPlanner(FullLoadConfig config) {
        this.config = config;
    }

    /** The procedure call for {@code unit}: prepare, one dataset import, or the completeness check. */
    Unit plan(ImportUnit unit, FullLoadRequest request, ImportState state, String manifestKey) {
        return switch (unit) {
            case Prepare _ ->
                new Unit(
                        "full_prepare",
                        List.of(
                                request.dataPackage(),
                                request.versionId(),
                                config.landingBucket(),
                                config.region(),
                                manifestKey));
            case ImportDataset(String dataset) ->
                new Unit(
                        "full_import_dataset",
                        List.of(
                                state.releaseId(),
                                dataset,
                                config.landingBucket(),
                                config.region(),
                                csvKey(request.landingVersion(), dataset)));
            case Check _ -> new Unit("full_check", List.of(state.releaseId()));
        };
    }

    /** The Landing key of the dataset's extracted CSV; empty when the unit is not an import. */
    static Optional<String> csvKeyFor(ImportUnit unit, KeyLayout.PackageVersion version) {
        return unit instanceof ImportDataset(String dataset) ? Optional.of(csvKey(version, dataset)) : Optional.empty();
    }

    private static String csvKey(KeyLayout.PackageVersion version, String dataset) {
        return KeyLayout.extractedCsvKey(version, Dataset.named(dataset), dataset + ".csv");
    }
}
