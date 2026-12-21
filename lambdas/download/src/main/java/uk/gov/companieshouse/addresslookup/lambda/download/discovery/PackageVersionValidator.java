package uk.gov.companieshouse.addresslookup.lambda.download.discovery;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.commons.lang3.StringUtils;
import uk.gov.companieshouse.addresslookup.lambda.download.failure.NeedsAttentionException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.PermanentFailureException;
import uk.gov.companieshouse.release.model.DatasetDefault;
import uk.gov.companieshouse.release.model.Download;
import uk.gov.companieshouse.release.model.PackageVersionData;

/** Checks an OS version listing and its order summaries against the configured datasets. */
final class PackageVersionValidator {
    private final List<DatasetDefault> datasets;

    PackageVersionValidator(List<DatasetDefault> datasets) {
        this.datasets = List.copyOf(datasets);
    }

    /** Finds the ZIP and order summary of every configured dataset. A missing file needs attention. */
    Map<DatasetDefault, DatasetDownloads> downloads(PackageVersionData version)
            throws NeedsAttentionException {
        // A HashMap, as before: its order is the order of the manifest, and so of the release ID.
        Map<DatasetDefault, DatasetDownloads> downloads = new HashMap<>();
        for (DatasetDefault dataset : datasets) {
            Download zip = listedFile(version, dataset.name() + ".zip");
            Download orderSummary = listedFile(version, dataset.name() + "_orderSummary.json");
            check(zip.md5() != null, String.format("md5 value missing for %s ZIP download", dataset.name()));
            check(zip.size() > 0, "INVALID_ZIP_SIZE: expected a positive byte count");
            downloads.put(dataset, new DatasetDownloads(zip, orderSummary));
        }
        check(!downloads.isEmpty(), "No Data to update");
        return downloads;
    }

    void verify(OrderSummary orderSummary, DatasetDefault dataset) throws NeedsAttentionException {
        check(
                !StringUtils.isEmpty(orderSummary.featureName()),
                String.format("featureName missing from Order Summary for [%s]", dataset.name()));
        check(
                orderSummary.featureName().replace("-", "_").equals(dataset.name()),
                String.format(
                        "featureName [%s] does not match expected value [%s] for the Order Summary",
                        orderSummary.featureName(), dataset.name()));
        if (!dataset.version().equals(orderSummary.schemaVersion())) {
            throw new NeedsAttentionException(
                    NeedsAttentionException.UNSUPPORTED_SCHEMA_VERSION,
                    dataset.name() + "_orderSummary.json",
                    String.format(
                            "Order summary version wrong, expecting [%s], actual [%s], for dataset [%s]",
                            dataset.version(), orderSummary.schemaVersion(), dataset.name()),
                    null);
        }
        check(
                orderSummary.recordCount() > -1,
                String.format(
                        "Order summary record count invalid [%s], for dataset [%s]",
                        orderSummary.recordCount(), dataset.name()));
        check(
                orderSummary.validFromDate() == null
                        || orderSummary.validFromDate().isBefore(orderSummary.validToDate()),
                String.format(
                        "To Date [%s] is not after From Date [%s] for dataset [%s]",
                        orderSummary.validToDate(), orderSummary.validFromDate(), dataset.name()));
    }

    /** The release date: the validToDate every order summary shares. */
    LocalDate commonTargetDate(Map<String, OrderSummary> orderSummaries) throws PermanentFailureException {
        LocalDate targetDate = orderSummaries.get(datasets.getFirst().name()).validToDate();
        boolean common =
                orderSummaries.values().stream()
                        .map(OrderSummary::validToDate)
                        .allMatch(toDate -> toDate != null && toDate.equals(targetDate));
        if (!common) {
            throw PermanentFailureException.builder().description("No common contiguous release").build();
        }
        return targetDate;
    }

    private static Download listedFile(PackageVersionData version, String fileName)
            throws NeedsAttentionException {
        return version.downloads().stream()
                .filter(download -> download != null && fileName.equals(download.fileName()))
                .findFirst()
                .orElseThrow(
                        () -> new NeedsAttentionException(
                                NeedsAttentionException.DATASET_MISSING,
                                fileName,
                                String.format("Failed to find entry for [%s]", fileName),
                                null));
    }
}
