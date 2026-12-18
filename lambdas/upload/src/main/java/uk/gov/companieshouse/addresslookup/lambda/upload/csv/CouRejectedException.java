package uk.gov.companieshouse.addresslookup.lambda.upload.csv;

import uk.gov.companieshouse.release.model.Dataset;

/**
 * A COU failed validation, so nothing may be applied and an operator must look. Carries the reason
 * code for the structured log and the alarm metric filter.
 */
public class CouRejectedException extends RuntimeException {
    private final ReasonCode reasonCode;
    private final Dataset dataset;

    public CouRejectedException(ReasonCode reasonCode, Dataset dataset, String detail) {
        this(reasonCode, dataset, detail, null);
    }

    public CouRejectedException(ReasonCode reasonCode, Dataset dataset, String detail, Throwable cause) {
        super(detail == null ? reasonCode.name() : reasonCode + ": " + detail, cause);
        this.reasonCode = reasonCode;
        this.dataset = dataset;
    }

    public ReasonCode reasonCode() {
        return reasonCode;
    }

    /** The dataset that failed, or null when the failure is release-level. */
    public Dataset dataset() {
        return dataset;
    }
}
