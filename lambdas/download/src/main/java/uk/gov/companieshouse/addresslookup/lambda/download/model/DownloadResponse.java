package uk.gov.companieshouse.addresslookup.lambda.download.model;

import uk.gov.companieshouse.release.model.SupplyType;
import java.util.List;

public record DownloadResponse(Status status, SupplyType mode, String version, int filesDone, int filesRemaining, List<String> failed) {
    public enum Status {
        IN_PROGRESS, COMPLETE, NOTHING_NEW, NEEDS_ATTENTION;
    }
}
