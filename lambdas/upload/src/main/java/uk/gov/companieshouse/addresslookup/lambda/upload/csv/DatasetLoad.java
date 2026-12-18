package uk.gov.companieshouse.addresslookup.lambda.upload.csv;

import java.util.LinkedHashMap;
import uk.gov.companieshouse.release.model.Dataset;

/**
 * One dataset's validated and collapsed COU rows: the raw row count for the import ledger and the
 * per-key survivor map for the applier. Insertion order is kept so applies are deterministic.
 */
public record DatasetLoad(
        Dataset dataset, String fileName, long rawRows, LinkedHashMap<Long, CollapsedRow> collapsed) {

    /** The name the manifest and the import ledger record for a dataset's main CSV. */
    public static String mainFileName(Dataset dataset) {
        return dataset.datasetName() + ".csv";
    }

    public long deleteCount() {
        return collapsed.values().stream().filter(row -> row.operation() == Operation.DELETE).count();
    }

    public long upsertCount() {
        return collapsed.size() - deleteCount();
    }
}
