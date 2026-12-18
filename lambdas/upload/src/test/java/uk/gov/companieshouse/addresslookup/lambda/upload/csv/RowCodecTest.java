package uk.gov.companieshouse.addresslookup.lambda.upload.csv;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** The encoded-row contract between CouCsvReader and TableWriter. */
class RowCodecTest {
    @Test
    void roundTripsValuesKeepingNullDistinctFromEmpty() {
        var encoded = RowCodec.encode(new String[]{"42", null, "", "éaston"});

        var decoded = RowCodec.decode(encoded, 4);

        assertArrayEquals(new String[]{"42", null, "", "éaston"}, decoded);
        assertNull(decoded[1]);
        assertEquals("", decoded[2]);
    }

    @Test
    void rejectsAFieldTooLongForTheTwoByteLength() {
        var oversized = "x".repeat(0xfffe + 1);

        var e = assertThrows(IllegalArgumentException.class, () -> RowCodec.encode(new String[]{oversized}));

        assertEquals("CSV field exceeds 65534 bytes", e.getMessage());
    }

    @Test
    void rejectsARowMissingWholeColumns() {
        var encoded = RowCodec.encode(new String[]{"ab"});

        var e = assertThrows(IllegalStateException.class, () -> RowCodec.decode(encoded, 2));

        assertEquals("Truncated encoded row at column 1", e.getMessage());
    }

    @Test
    void rejectsACutOffFieldValue() {
        var e = assertThrows(IllegalStateException.class, () -> RowCodec.decode(new byte[]{0, 5, 'a'}, 1));

        assertEquals("Truncated encoded row at column 0", e.getMessage());
    }

    @Test
    void rejectsTrailingBytes() {
        var encoded = RowCodec.encode(new String[]{"a", "b"});

        var e = assertThrows(IllegalStateException.class, () -> RowCodec.decode(encoded, 1));

        assertEquals("Encoded row has trailing bytes", e.getMessage());
    }
}
