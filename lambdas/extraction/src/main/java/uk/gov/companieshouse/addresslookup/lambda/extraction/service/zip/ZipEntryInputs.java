package uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;

/** Opens the decompressed content stream of a ZIP entry. */
final class ZipEntryInputs {
    // commons-compress inflates through a 512-byte input buffer; a larger one cuts per-call overhead.
    private static final int INFLATE_BUFFER_BYTES = 256 * 1024;

    private ZipEntryInputs() {}

    static InputStream open(ZipFile zip, ZipArchiveEntry entry) throws IOException {
        InputStream raw = entry.getMethod() == ZipEntry.DEFLATED ? zip.getRawInputStream(entry) : null;
        if (raw == null)
            return zip.getInputStream(entry);
        // A raw inflater needs one extra byte after the stream, as in ZipFile.getInputStream.
        var padded = new SequenceInputStream(raw, new ByteArrayInputStream(new byte[1]));
        return new RawEntryInputStream(padded);
    }

    /** Inflates a raw ZIP entry and releases the native inflater when closed. */
    private static final class RawEntryInputStream extends InflaterInputStream {
        private final Inflater inflater;

        RawEntryInputStream(InputStream in) {
            this(in, new Inflater(true));
        }

        private RawEntryInputStream(InputStream in, Inflater inflater) {
            super(in, inflater, INFLATE_BUFFER_BYTES);
            this.inflater = inflater;
        }

        @Override
        protected void fill() throws IOException {
            try {
                super.fill();
            } catch (EOFException _) {
                throw new ZipException("Truncated ZIP entry data");
            }
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                inflater.end();
            }
        }
    }
}
