package uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.ArchiveValidationException;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.ExtractionProperties;

/** Opens and structurally validates a ZIP archive against the dataset extraction policy. */
final class ZipArchiveValidator {
    private static final String TOO_MANY_ZIP_ENTRIES = "Too many ZIP entries";

    private ZipArchiveValidator() {}

    /** Opens the archive after bounding the entry count declared in the central directory. */
    static ZipFile open(S3ZipChannel channel, int maxEntries) throws IOException {
        validateIndexEntryCount(channel, maxEntries);
        try {
            return ZipFile.builder().setSeekableByteChannel(channel).setMaxNumberOfDisks(1).get();
        } catch (IOException failure) {
            if (failure.getCause() instanceof ZipException invalid)
                throw invalid;
            throw failure;
        }
    }

    /** Returns the entries ordered by local header offset. */
    static List<ZipArchiveEntry> sortedEntries(
            ZipFile zip, ExtractionProperties.DatasetPolicy policy) throws ArchiveValidationException {
        var entries = Collections.list(zip.getEntries());
        check(
                entries.size() <= policy.maxEntries(),
                () -> new ArchiveValidationException(TOO_MANY_ZIP_ENTRIES));
        entries.sort(Comparator.comparingLong(ZipArchiveEntry::getLocalHeaderOffset));
        return entries;
    }

    /** Validates every entry and the archive totals, returning the member names. */
    static Set<String> validate(
            S3ZipChannel channel,
            ZipFile zip,
            List<ZipArchiveEntry> entries,
            String dataset,
            ExtractionProperties.DatasetPolicy policy)
            throws IOException {
        var names = new HashSet<String>();
        long archiveExpanded = 0;
        long archiveCompressed = 0;
        long previousEnd = 0;
        for (ZipArchiveEntry entry : entries) {
            validateEntryName(entry, dataset, names, policy);
            validateLocalHeader(channel, entry);
            check(
                    entry.getDiskNumberStart() == 0
                            && !entry.getGeneralPurposeBit().usesEncryption()
                            && (entry.getMethod() == ZipEntry.STORED || entry.getMethod() == ZipEntry.DEFLATED)
                            && zip.canReadEntryData(entry),
                    () -> new ArchiveValidationException("Unsupported ZIP member: " + entry.getName()));
            long expanded = entry.getSize();
            long compressed = entry.getCompressedSize();
            long start = entry.getDataOffset();
            check(
                    expanded >= 0
                            && compressed >= 0
                            && entry.getCrc() >= 0
                            && start >= previousEnd
                            && start <= channel.size()
                            && compressed <= channel.size() - start
                            && (entry.getMethod() != ZipEntry.STORED || expanded == compressed),
                    () -> new ZipException("Invalid ZIP member metadata: " + entry.getName()));
            previousEnd = start + compressed;
            check(
                    expanded <= policy.maxExtractedBytes() - archiveExpanded,
                    () -> new ZipException("Expanded archive exceeds maximum allowed size"));
            archiveExpanded += expanded;
            check(
                    compressed <= channel.size() - archiveCompressed,
                    () -> new ZipException("Invalid ZIP archive compressed size"));
            archiveCompressed += compressed;
            check(
                    !exceedsRatio(expanded, compressed, policy.maxEntryCompressionRatio()),
                    () -> new ZipException("ZIP entry exceeds maximum compression ratio"));
        }
        check(
                !exceedsRatio(archiveExpanded, archiveCompressed, policy.maxArchiveCompressionRatio()),
                () -> new ZipException("ZIP archive exceeds maximum compression ratio"));
        return names;
    }

    private static void validateEntryName(
            ZipEntry entry, String dataset, Set<String> names, ExtractionProperties.DatasetPolicy policy)
            throws ArchiveValidationException {
        String name = entry.getName();
        check(
                names.size() < policy.maxEntries() && names.add(name),
                () -> new ArchiveValidationException("Too many or duplicate ZIP entries"));
        check(
                !entry.isDirectory() && !name.contains("/") && !name.contains("\\") && !name.contains(".."),
                () -> new ArchiveValidationException("Unexpected ZIP member path"));
        check(
                EntryAction.of(name, dataset, policy) != null,
                () -> new ArchiveValidationException("Unexpected ZIP member: " + name));
    }

    private static void validateLocalHeader(S3ZipChannel channel, ZipArchiveEntry entry)
            throws IOException {
        long offset = entry.getLocalHeaderOffset();
        check(
                offset >= 0 && offset <= channel.size() - 30,
                () -> new ZipException("Invalid ZIP local header offset: " + entry.getName()));
        byte[] header = new byte[30];
        channel.position(offset);
        readFully(channel, header);
        ByteBuffer fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        int nameLength = Short.toUnsignedInt(fields.getShort(26));
        int extraLength = Short.toUnsignedInt(fields.getShort(28));
        byte[] name = entry.getRawName();
        check(
                fields.getInt(0) == 0x04034b50
                        && Short.toUnsignedInt(fields.getShort(6)) == entry.getRawFlag()
                        && Short.toUnsignedInt(fields.getShort(8)) == entry.getMethod()
                        && nameLength == name.length
                        && offset + 30L + nameLength + extraLength == entry.getDataOffset()
                        && entry.getDataOffset() <= channel.size(),
                () -> new ZipException("ZIP local header differs from index: " + entry.getName()));
        byte[] localName = new byte[nameLength];
        readFully(channel, localName);
        check(
                Arrays.equals(name, localName),
                () -> new ZipException("ZIP member name differs from index: " + entry.getName()));
    }

    private static void validateIndexEntryCount(S3ZipChannel channel, int limit) throws IOException {
        int maxTail = (int) Math.min(channel.size(), 65_535L + 22);
        if (maxTail < 22)
            throw new ZipException("Missing ZIP central directory");
        for (int tailLength = 22;; tailLength = Math.min(maxTail, tailLength * 2)) {
            byte[] tail = new byte[tailLength];
            channel.position(channel.size() - tailLength);
            readFully(channel, tail);
            var footer = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = tailLength - 22; i >= 0; i--) {
                if (footer.getInt(i) != 0x06054b50
                        || i + 22 + Short.toUnsignedInt(footer.getShort(i + 20)) != tailLength)
                    continue;
                check(
                        footer.getInt(i + 4) == 0
                                && Short.toUnsignedInt(footer.getShort(i + 8))
                                        == Short.toUnsignedInt(footer.getShort(i + 10)),
                        () -> new ZipException("Unsupported multi-disk ZIP"));
                int count = Short.toUnsignedInt(footer.getShort(i + 10));
                check(
                        count <= limit || count == 0xffff,
                        () -> new ArchiveValidationException(TOO_MANY_ZIP_ENTRIES));
                long locatorAt = channel.size() - tailLength + i - 20;
                if (validateZip64EntryCount(channel, locatorAt, count, limit))
                    return;
                check(count != 0xffff, () -> new ZipException("Missing ZIP64 locator"));
                return;
            }
            if (tailLength == maxTail)
                break;
        }
        throw new ZipException("Missing ZIP central directory");
    }

    private static boolean validateZip64EntryCount(
            S3ZipChannel channel, long locatorAt, int count, int limit) throws IOException {
        if (locatorAt < 0)
            return false;
        byte[] locatorBytes = new byte[20];
        channel.position(locatorAt);
        readFully(channel, locatorBytes);
        var locator = ByteBuffer.wrap(locatorBytes).order(ByteOrder.LITTLE_ENDIAN);
        if (locator.getInt(0) != 0x07064b50)
            return false;
        check(
                locator.getInt(4) == 0 && locator.getInt(16) == 1,
                () -> new ZipException("Invalid ZIP64 locator"));
        long zip64At = locator.getLong(8);
        check(
                zip64At >= 0 && zip64At <= channel.size() - 56,
                () -> new ZipException("Invalid ZIP64 index offset"));
        byte[] zip64Bytes = new byte[56];
        channel.position(zip64At);
        readFully(channel, zip64Bytes);
        var zip64 = ByteBuffer.wrap(zip64Bytes).order(ByteOrder.LITTLE_ENDIAN);
        check(
                zip64.getInt(0) == 0x06064b50
                        && zip64.getLong(4) >= 44
                        && zip64.getInt(16) == 0
                        && zip64.getInt(20) == 0
                        && zip64.getLong(24) == zip64.getLong(32)
                        && (count == 0xffff || count == zip64.getLong(32)),
                () -> new ZipException("Invalid ZIP64 index"));
        check(
                zip64.getLong(32) >= 0 && zip64.getLong(32) <= limit,
                () -> new ArchiveValidationException(TOO_MANY_ZIP_ENTRIES));
        return true;
    }

    private static void readFully(S3ZipChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0)
                throw new ZipException("Truncated ZIP local header");
        }
    }

    private static boolean exceedsRatio(long expanded, long compressed, int maxRatio) {
        return expanded > 0 && (expanded - 1) / maxRatio >= Math.max(1, compressed);
    }
}
