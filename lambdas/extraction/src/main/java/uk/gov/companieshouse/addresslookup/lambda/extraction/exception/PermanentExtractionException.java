package uk.gov.companieshouse.addresslookup.lambda.extraction.exception;

/** Bad input, configuration or data integrity problem: a retry will fail the same way. */
public final class PermanentExtractionException extends ExtractionFailureException {
    public PermanentExtractionException(String message, Throwable cause) {
        super(message, cause);
    }
}
