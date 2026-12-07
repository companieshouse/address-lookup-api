package uk.gov.companieshouse.addresslookup.lambda.extraction.exception;

import java.io.IOException;

public class CsvHeaderException extends IOException {
    public CsvHeaderException(String msg) {
        super(msg);
    }
}
