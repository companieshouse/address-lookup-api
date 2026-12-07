package uk.gov.companieshouse.addresslookup.lambda.extraction.exception;

import java.io.IOException;

public class ArchiveValidationException extends IOException {
    public ArchiveValidationException(String msg) {
        super(msg);
    }
}
