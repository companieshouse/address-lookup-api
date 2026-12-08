package uk.gov.companieshouse.addresslookup.lambda.extraction.service.csv;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipException;
import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.CsvHeaderException;

final class CsvHeaderValidatorTest {
    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void readsOnlyFirstLine() throws Exception {
        assertArrayEquals(
                bytes("a,b\n"), CsvHeaderValidator.readHeader(new ByteArrayInputStream(bytes("a,b\n1,2\n"))));
    }

    @Test
    void rejectsOversizedHeader() {
        var input = new ByteArrayInputStream(new byte[CsvHeaderValidator.MAX_CSV_HEADER_BYTES + 2]);
        assertThrows(ZipException.class, () -> CsvHeaderValidator.readHeader(input));
    }

    @Test
    void validatesHeaderAgainstExpected() {
        assertDoesNotThrow(() -> CsvHeaderValidator.validate(bytes("a,b\n"), "a,b"));
        assertThrows(
                CsvHeaderException.class, () -> CsvHeaderValidator.validate(bytes("a,b,c\n"), "a,b"));
        assertThrows(CsvHeaderException.class, () -> CsvHeaderValidator.validate(bytes("a,c\n"), "a,b"));
        assertThrows(CsvHeaderException.class, () -> CsvHeaderValidator.validate(bytes("a\n"), "a\nb"));
    }
}
