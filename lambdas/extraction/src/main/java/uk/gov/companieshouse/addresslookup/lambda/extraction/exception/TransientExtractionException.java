package uk.gov.companieshouse.addresslookup.lambda.extraction.exception;

/** Timeout, I/O or S3 availability problem: re-invoking with the same input can succeed. */
public final class TransientExtractionException extends ExtractionFailureException {
    public TransientExtractionException(String message, Throwable cause) {
        super(message, cause);
    }
}
