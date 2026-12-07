package uk.gov.companieshouse.addresslookup.lambda.extraction.exception;

/** Failure of one extraction invocation; the subclass says whether a retry can succeed. */
public class ExtractionFailureException extends RuntimeException {
    public ExtractionFailureException(String message, Throwable cause) {
        super(message, cause);
    }
}
