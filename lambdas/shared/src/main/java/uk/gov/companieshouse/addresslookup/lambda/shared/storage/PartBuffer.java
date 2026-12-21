package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/** A reusable part buffer that grows on demand up to its cap, so small objects stay small. */
final class PartBuffer {
    // Parts are read in slices so hashing starts before the whole part is read, and buffers grow lazily.
    private static final int READ_SLICE_BYTES = 4 * 1024 * 1024;

    private final int cap;
    private byte[] data = new byte[0];

    PartBuffer(int cap) {
        this.cap = cap;
    }

    byte[] data() {
        return data;
    }

    /** Reads up to one slice at {@code from}; returns 0 only at end of stream or when full. */
    int fillSlice(InputStream in, int from, int max) throws IOException {
        int want = Math.min(READ_SLICE_BYTES, Math.min(max, cap) - from);
        if (want <= 0)
            return 0;
        if (data.length < from + want) {
            data = Arrays.copyOf(data, Math.clamp(data.length * 2L, from + want, cap));
        }
        int read = 0;
        while (read < want) {
            int n = in.read(data, from + read, want - read);
            if (n < 0)
                break;
            read += n;
        }
        return read;
    }
}
