package uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.util.zip.CRC32;
import java.util.zip.ZipException;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.junit.jupiter.api.Test;

final class VerifiedEntryInputStreamTest {
    private static final byte[] DATA = "hello".getBytes();

    private static ZipArchiveEntry entry(long size, long crc) {
        var entry = new ZipArchiveEntry("a.csv");
        entry.setSize(size);
        entry.setCrc(crc);
        entry.setCompressedSize(3);
        return entry;
    }

    private static long crc(byte[] data) {
        var crc = new CRC32();
        crc.update(data);
        return crc.getValue();
    }

    private static VerifiedEntryInputStream stream(long size, long crc, long max) {
        return new VerifiedEntryInputStream(new ByteArrayInputStream(DATA), entry(size, crc), max);
    }

    @Test
    void readsBulkAndSingleBytesWhenSizeAndCrcMatch() throws Exception {
        try (var in = stream(5, crc(DATA), 100)) {
            assertEquals('h', in.read());
            assertEquals(4, in.read(new byte[10], 0, 10));
            assertEquals(-1, in.read(new byte[10], 0, 10));
            assertEquals(5, in.expandedBytes());
            assertEquals(3, in.compressedBytes());
        }
        try (var in = stream(5, crc(DATA), 100)) {
            assertEquals(5, in.readAllBytes().length);
            assertEquals(-1, in.read());
        }
    }

    @Test
    void rejectsCrcOrSizeMismatchAtEnd() throws Exception {
        try (var in = stream(5, 1, 100)) {
            assertThrows(ZipException.class, in::readAllBytes);
        }
        try (var in = stream(7, crc(DATA), 100)) {
            assertEquals(5, in.read(new byte[10], 0, 10));
            assertThrows(ZipException.class, in::read);
        }
    }

    @Test
    void rejectsExpansionBeyondLimitOrDeclaredSize() throws Exception {
        try (var in = stream(5, crc(DATA), 2)) {
            assertThrows(ZipException.class, in::readAllBytes);
        }
        try (var in = stream(2, crc(DATA), 100)) {
            assertThrows(ZipException.class, () -> in.read(new byte[10], 0, 10));
        }
        try (var in = stream(0, 0, 100)) {
            assertThrows(ZipException.class, in::read);
        }
    }
}
