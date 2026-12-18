package uk.gov.companieshouse.addresslookup.lambda.upload.csv;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * A compact length-prefixed UTF-8 encoding of one parsed CSV row, so collapsed rows stay near the
 * raw size in memory instead of holding String arrays. Each field is a two-byte big-endian length
 * followed by its UTF-8 bytes; 0xFFFF marks NULL, kept distinct from an empty string exactly as
 * COPY does.
 */
public final class RowCodec {
    /** The length value that marks a NULL field. */
    public static final short NULL_MARKER = (short) 0xffff;

    private static final int MAX_FIELD_BYTES = 0xfffe;

    private RowCodec() {}

    public static byte[] encode(String[] values) {
        var out = new ByteArrayOutputStream();
        for (String value : values) {
            if (value == null) {
                writeShort(out, NULL_MARKER);
                continue;
            }
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_FIELD_BYTES)
                throw new IllegalArgumentException("CSV field exceeds " + MAX_FIELD_BYTES + " bytes");
            writeShort(out, (short) bytes.length);
            out.write(bytes, 0, bytes.length);
        }
        return out.toByteArray();
    }

    /** Decodes into a fresh array; the result has exactly {@code columnCount} entries. */
    public static String[] decode(byte[] encoded, int columnCount) {
        var values = new String[columnCount];
        int position = 0;
        for (int column = 0; column < columnCount; column++) {
            if (position + 2 > encoded.length)
                throw new IllegalStateException("Truncated encoded row at column " + column);
            int length = ((encoded[position] & 0xff) << 8) | (encoded[position + 1] & 0xff);
            position += 2;
            if (length == (NULL_MARKER & 0xffff)) {
                values[column] = null;
                continue;
            }
            if (position + length > encoded.length)
                throw new IllegalStateException("Truncated encoded row at column " + column);
            values[column] = new String(encoded, position, length, StandardCharsets.UTF_8);
            position += length;
        }
        if (position != encoded.length)
            throw new IllegalStateException("Encoded row has trailing bytes");
        return values;
    }

    private static void writeShort(ByteArrayOutputStream out, short value) {
        out.write((value >> 8) & 0xff);
        out.write(value & 0xff);
    }
}
