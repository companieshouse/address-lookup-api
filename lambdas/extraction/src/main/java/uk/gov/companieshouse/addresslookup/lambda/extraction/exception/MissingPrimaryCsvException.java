package uk.gov.companieshouse.addresslookup.lambda.extraction.exception;

import java.io.IOException;

public class MissingPrimaryCsvException extends IOException {
    public MissingPrimaryCsvException(String msg) {
        super(msg);
    }
}
