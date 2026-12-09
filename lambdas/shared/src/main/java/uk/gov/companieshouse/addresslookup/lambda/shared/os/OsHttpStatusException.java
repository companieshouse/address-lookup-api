package uk.gov.companieshouse.addresslookup.lambda.shared.os;

/** The OS Downloads API returned a status that is not 200 and not a redirect. */
public final class OsHttpStatusException extends IllegalArgumentException {
    private final int statusCode;

    public OsHttpStatusException(int statusCode) {
        super("OS HTTP status " + statusCode);
        this.statusCode = statusCode;
    }

    public int statusCode() {
        return statusCode;
    }
}

