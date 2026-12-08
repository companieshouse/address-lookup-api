package uk.gov.companieshouse.addresslookup.lambda.extraction.service.csv;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.CsvHeaderException;

/** Reads the first line of a CSV stream and checks it against the pinned schema header. */
public final class CsvHeaderValidator {
    public static final int MAX_CSV_HEADER_BYTES = 64 * 1024;

    private CsvHeaderValidator() {}

    public static byte[] readHeader(InputStream input) throws IOException {
        var header = new ByteArrayOutputStream();
        int value;
        while ((value = input.read()) != -1) {
            header.write(value);
            if (header.size() > MAX_CSV_HEADER_BYTES) {
                throw new ZipException("CSV header exceeds maximum allowed size");
            }
            if (value == '\n')
                break;
        }
        return header.toByteArray();
    }

    public static void validate(byte[] header, String expectedHeader) throws IOException {
        try (CSVParser parser =
                CSVParser.parse(
                        new String(header, StandardCharsets.UTF_8),
                        CSVFormat.DEFAULT
                                .builder()
                                .setHeader()
                                .setSkipHeaderRecord(true)
                                .setIgnoreEmptyLines(false)
                                .setTrim(false)
                                .get())) {
            List<String> headers = parser.getHeaderNames();
            List<String> expectedFields = parseExpectedHeader(expectedHeader);
            check(
                    headers.size() == expectedFields.size(),
                    () -> new CsvHeaderException("Header size mismatch"));
            check(headers.equals(expectedFields), () -> new CsvHeaderException("Header mismatch"));
        }
    }

    private static List<String> parseExpectedHeader(String expectedHeader) throws IOException {
        try (CSVParser parser = CSVParser.parse(expectedHeader, CSVFormat.DEFAULT)) {
            var records = parser.getRecords();
            check(
                    records.size() == 1,
                    () -> new CsvHeaderException("Expected schema header must contain one CSV record"));
            return records.getFirst().toList();
        }
    }
}
