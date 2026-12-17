package uk.gov.companieshouse.addresslookup.dboperation.bundle;

import static uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException.Code.BUNDLE_TOO_LARGE;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException;

/** Copies a stream to a file, failing once a byte limit is exceeded. */
final class SizeLimitedCopy {
    private static final int COPY_BUFFER_BYTES = 64 * 1024;

    private SizeLimitedCopy() {}

    /**
     * Copies {@code zipInputStream} to {@code targetPath} and returns the bytes copied. Fails once
     * {@code maxBytes} is exceeded.
     */
    static long copy(InputStream zipInputStream, Path targetPath, long maxBytes) throws IOException {
        long copiedBytes = 0;
        byte[] copyByteBuffer = new byte[COPY_BUFFER_BYTES];
        try (OutputStream extractedFileOutputStream = Files.newOutputStream(targetPath)) {
            int bytesReadCount;
            while ((bytesReadCount = zipInputStream.read(copyByteBuffer)) != -1) {
                copiedBytes += bytesReadCount;
                if (copiedBytes > maxBytes)
                    throw new MigrationException(
                            BUNDLE_TOO_LARGE, "Snapshot exceeds " + maxBytes + " bytes");
                extractedFileOutputStream.write(copyByteBuffer, 0, bytesReadCount);
            }
        }
        return copiedBytes;
    }
}
