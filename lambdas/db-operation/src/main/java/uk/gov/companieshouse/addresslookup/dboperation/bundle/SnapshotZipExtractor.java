package uk.gov.companieshouse.addresslookup.dboperation.bundle;

import static uk.gov.companieshouse.addresslookup.dboperation.bundle.SnapshotEntryValidator.MIGRATIONS_DIR_NAME;
import static uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException.Code.BUNDLE_INVALID;
import static uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException.Code.BUNDLE_TOO_LARGE;
import static uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException.Code.MIGRATIONS_NOT_FOUND;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException;

/**
 * Copies a Flyway snapshot zip to local disk, calculates its SHA-256 checksum and extracts it
 * defensively. Entry-level safety is {@link SnapshotEntryValidator}'s, the byte limits are
 * {@link SizeLimitedCopy}'s.
 */
public final class SnapshotZipExtractor {

    private SnapshotZipExtractor() {}

    /**
     * Result of {@link #copyAndExtract}.
     *
     * @param extractedRootDir extracted root directory, which contains {@code migrations/}
     * @param zipFileSha256 SHA-256 checksum of the copied zip file, in lower-case hexadecimal
     * @param copiedZipFileBytes size of the copied zip file in bytes
     * @param sqlFileCount number of extracted migration SQL files
     */
    public record ExtractedSnapshot(
            Path extractedRootDir,
            String zipFileSha256,
            long copiedZipFileBytes,
            int sqlFileCount) {
        public Path migrations() {
            return extractedRootDir.resolve(MIGRATIONS_DIR_NAME);
        }
    }

    /**
     * Streams {@code inputStreamZipFile} to {@code tempWorkDir/snapshot.zip} (bounded by {@code
     * maxZipFileBytes}), then extracts it into {@code tempWorkDir/root}. The same {@code
     * maxZipFileBytes} also bounds the total expanded size, and {@code maxZipFileEntries} bounds
     * the number of zip entries.
     *
     * @throws MigrationException if the zip is invalid, too large, unsafe, misnamed or contains no
     *     migrations
     */
    public static ExtractedSnapshot copyAndExtract(
            InputStream inputStreamZipFile,
            Path tempWorkDir,
            long maxZipFileBytes,
            int maxZipFileEntries)
            throws IOException {
        Path tempZipFilePath = tempWorkDir.resolve("snapshot.zip");
        MessageDigest sha256Digest = sha256();
        long copiedZipFileBytes =
                SizeLimitedCopy.copy(
                        new DigestInputStream(inputStreamZipFile, sha256Digest),
                        tempZipFilePath,
                        maxZipFileBytes);
        Path extractedRootDir = Files.createDirectories(tempWorkDir.resolve("root")).toRealPath();

        int extractedSqlFileCount =
                extractZipFileEntries(
                        tempZipFilePath, extractedRootDir, maxZipFileBytes, maxZipFileEntries);

        validateAtLeastOneMigrationSqlFile(extractedSqlFileCount);
        return new ExtractedSnapshot(
                extractedRootDir,
                HexFormat.of().formatHex(sha256Digest.digest()),
                copiedZipFileBytes,
                extractedSqlFileCount);
    }

    /**
     * Validates each zip entry before writing it under {@code extractedRootDir}. Returns the number
     * of SQL files written.
     */
    private static int extractZipFileEntries(
            Path tempZipFilePath,
            Path extractedRootDir,
            long maxZipFileBytes,
            int maxZipFileEntries)
            throws IOException {
        int extractedSqlFileCount = 0;
        long totalExpandedByteCount = 0;
        try (ZipFile zipArchive = new ZipFile(tempZipFilePath.toFile())) {
            validateEntryCount(zipArchive, maxZipFileEntries);
            for (var zipEntries = zipArchive.entries(); zipEntries.hasMoreElements();) {
                ZipEntry zipEntry = zipEntries.nextElement();

                Path targetPath = SnapshotEntryValidator.validate(extractedRootDir, zipEntry);
                if (zipEntry.isDirectory()) {
                    Files.createDirectories(targetPath);
                    continue;
                }
                // Names such as migrations/V1__a.sql and migrations//V1__a.sql resolve to the same
                // file.
                if (Files.exists(targetPath))
                    throw new MigrationException(
                            BUNDLE_INVALID, "Duplicate snapshot entry: " + zipEntry.getName());

                totalExpandedByteCount +=
                        writeEntry(
                                zipArchive,
                                zipEntry,
                                targetPath,
                                maxZipFileBytes - totalExpandedByteCount);
                extractedSqlFileCount++;
            }
        } catch (ZipException e) {
            throw new MigrationException(BUNDLE_INVALID, "Snapshot is not a valid zip", e);
        }
        return extractedSqlFileCount;
    }

    /**
     * Writes one zip entry to disk, limited to {@code remainingByteAllowance}, and returns the
     * number of bytes written.
     */
    private static long writeEntry(
            ZipFile zipArchive, ZipEntry zipEntry, Path targetPath, long remainingByteAllowance)
            throws IOException {
        Files.createDirectories(targetPath.getParent());
        try (InputStream zipEntryStream = zipArchive.getInputStream(zipEntry)) {
            return SizeLimitedCopy.copy(zipEntryStream, targetPath, remainingByteAllowance);
        }
    }

    /**
     * Rejects a zip with more entries than {@code maxZipFileEntries}, before anything is extracted.
     */
    private static void validateEntryCount(ZipFile zipArchive, int maxZipFileEntries) {
        if (zipArchive.size() > maxZipFileEntries)
            throw new MigrationException(
                    BUNDLE_TOO_LARGE, "Snapshot has more than " + maxZipFileEntries + " entries");
    }

    /** Rejects a snapshot that contains no migration SQL files. */
    private static void validateAtLeastOneMigrationSqlFile(int extractedSqlFileCount) {
        if (extractedSqlFileCount == 0)
            throw new MigrationException(
                    MIGRATIONS_NOT_FOUND,
                    "Snapshot contains no migration SQL files under " + MIGRATIONS_DIR_NAME + "/");
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
