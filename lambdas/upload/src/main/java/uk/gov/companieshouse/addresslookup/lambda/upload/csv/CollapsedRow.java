package uk.gov.companieshouse.addresslookup.lambda.upload.csv;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;

/**
 * One key's surviving row after collapsing: the latest versionavailablefromdate seen, what it does
 * to the table, and the encoded values of every column except geometry.
 *
 * <p>The generated record methods compare {@code encoded} by identity, so they are overridden to
 * compare its content instead.
 */
public record CollapsedRow(Instant fromDate, Operation operation, String changetype, byte[] encoded) {
    @Override
    public boolean equals(Object other) {
        return other instanceof CollapsedRow(Instant otherFromDate, Operation otherOperation, String otherChangeType, byte[] otherEncoded)
                && Objects.equals(fromDate, otherFromDate)
                && operation == otherOperation
                && Objects.equals(changetype, otherChangeType)
                && Arrays.equals(encoded, otherEncoded);
    }

    @Override
    public int hashCode() {
        return Objects.hash(fromDate, operation, changetype, Arrays.hashCode(encoded));
    }

    @Override
    public String toString() {
        return "CollapsedRow[fromDate=" + fromDate
                + ", operation=" + operation
                + ", changetype=" + changetype
                + ", encoded=" + Arrays.toString(encoded) + "]";
    }
}
