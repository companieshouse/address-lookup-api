package uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.CRC32;
import java.util.zip.ZipException;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.jspecify.annotations.NonNull;

/** Enforces declared size, size limit and CRC while an entry is streamed. */
final class VerifiedEntryInputStream extends FilterInputStream {
    private final ZipArchiveEntry entry;
    private final long expandedLimit;
    private final CRC32 crc = new CRC32();
    private long entryExpanded;

    VerifiedEntryInputStream(InputStream input, ZipArchiveEntry entry, long max) {
        super(input);
        this.entry = entry;
        this.expandedLimit = max;
    }

    long expandedBytes() {
        return entryExpanded;
    }

    long compressedBytes() {
        return entry.getCompressedSize();
    }

    @Override
    public int read() throws IOException {
        int value = in.read();
        if (value == -1)
            finish();
        else {
            add(1);
            crc.update(value);
        }
        return value;
    }

    @Override
    public int read(byte @NonNull [] bytes, int offset, int length) throws IOException {
        int count = in.read(bytes, offset, length);
        if (count == -1)
            finish();
        else if (count > 0) {
            add(count);
            crc.update(bytes, offset, count);
        }
        return count;
    }

    private void add(int count) throws ZipException {
        entryExpanded += count;
        if (entryExpanded > expandedLimit || entryExpanded > entry.getSize())
            throw new ZipException("Expanded ZIP member exceeds declared size or limit");
    }

    private void finish() throws ZipException {
        if (entryExpanded != entry.getSize() || crc.getValue() != entry.getCrc())
            throw new ZipException("ZIP member size or CRC mismatch: " + entry.getName());
    }
}
