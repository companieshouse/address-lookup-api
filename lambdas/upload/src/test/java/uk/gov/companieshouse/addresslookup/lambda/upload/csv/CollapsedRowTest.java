package uk.gov.companieshouse.addresslookup.lambda.upload.csv;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class CollapsedRowTest {
    private static final Instant FROM = Instant.parse("2026-11-30T00:00:00Z");

    @Test
    void equalContentComparesEncodedBytesNotIdentity() {
        var first = new CollapsedRow(FROM, Operation.UPSERT, "New", new byte[]{1, 2, 3});
        var same = new CollapsedRow(FROM, Operation.UPSERT, "New", new byte[]{1, 2, 3});
        assertEquals(first, same);
        assertEquals(first.hashCode(), same.hashCode());
    }

    @Test
    void differentEncodedContentIsNotEqual() {
        var first = new CollapsedRow(FROM, Operation.UPSERT, "New", new byte[]{1, 2, 3});
        var other = new CollapsedRow(FROM, Operation.UPSERT, "New", new byte[]{1, 2, 4});
        assertNotEquals(first, other);
    }

    @Test
    void toStringShowsTheEncodedContent() {
        var row = new CollapsedRow(FROM, Operation.DELETE, "End Of Life", new byte[]{1, 2});
        assertTrue(row.toString().contains("[1, 2]"), "toString hid the encoded content: " + row);
    }
}
