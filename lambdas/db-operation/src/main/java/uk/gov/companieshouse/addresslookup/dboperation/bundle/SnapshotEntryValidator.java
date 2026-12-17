package uk.gov.companieshouse.addresslookup.dboperation.bundle;

import static uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException.Code.BUNDLE_INVALID;
import static uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException.Code.VALIDATION_FAILED;

import java.nio.file.Path;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException;

/**
 * Validates one zip entry of a snapshot archive before it is written. A snapshot holds {@code
 * migrations/**} and nothing else, so seed data can never reach a deployed database.
 */
final class SnapshotEntryValidator {
    /** Name of the only top-level directory allowed inside the snapshot zip. */
    public static final String MIGRATIONS_DIR_NAME = "migrations";

    /**
     * Allowed migration SQL file names: versioned ({@code V2026.001__desc.sql}) or repeatable
     * ({@code R__desc.sql}).
     */
    private static final Pattern SQL_FILE_NAME_PATTERN =
            Pattern.compile("(V\\d+(\\.\\d+)*+|R)__\\w+\\.sql");

    private static final String UNSAFE_ENTRY_MESSAGE_PREFIX = "Unsafe snapshot entry: ";

    private SnapshotEntryValidator() {}

    /**
     * Validates {@code zipEntry} against {@code extractedRootDir} and returns the target path. The
     * resolved path must sit inside {@code migrations/}, and every file must be a correctly named
     * migration SQL file directly in it. Flyway would otherwise skip a misnamed file or fail with a
     * generic error mid-run.
     */
    static Path validate(Path extractedRootDir, ZipEntry zipEntry) {
        Path migrationsDir = extractedRootDir.resolve(MIGRATIONS_DIR_NAME);
        Path targetPath = validateTargetPath(extractedRootDir, zipEntry.getName());
        if (!targetPath.startsWith(migrationsDir))
            throw new MigrationException(
                    BUNDLE_INVALID,
                    "Snapshot entry outside " + MIGRATIONS_DIR_NAME + "/: " + zipEntry.getName());
        if (!zipEntry.isDirectory())
            validateMigrationSqlFileName(targetPath, migrationsDir, zipEntry);
        return targetPath;
    }

    /**
     * Resolves a zip entry name against {@code root} and returns the target path. Rejects empty,
     * absolute, backslash, drive-letter, NUL and {@code ..}/{@code .} entry names (zip slip), and
     * any path that escapes {@code root}.
     */
    static Path validateTargetPath(Path root, String zipEntryName) {
        if (zipEntryName.isEmpty()
                || zipEntryName.startsWith("/")
                || zipEntryName.startsWith("\\")
                || zipEntryName.contains("\\")
                || zipEntryName.contains(":")
                || zipEntryName.contains("\0"))
            throw new MigrationException(
                    BUNDLE_INVALID, UNSAFE_ENTRY_MESSAGE_PREFIX + zipEntryName);
        for (String segment : zipEntryName.split("/"))
            if (segment.equals("..") || segment.equals("."))
                throw new MigrationException(
                        BUNDLE_INVALID, UNSAFE_ENTRY_MESSAGE_PREFIX + zipEntryName);
        Path targetPath = root.resolve(zipEntryName).normalize();
        if (!targetPath.startsWith(root))
            throw new MigrationException(
                    BUNDLE_INVALID, UNSAFE_ENTRY_MESSAGE_PREFIX + zipEntryName);
        return targetPath;
    }

    /**
     * Requires every file to be named {@code V<version>__<description>.sql} or {@code
     * R__<description>.sql} and to sit directly in {@code migrations/}.
     */
    private static void validateMigrationSqlFileName(
            Path targetSqlFilePath, Path migrationsDir, ZipEntry zipEntry) {
        String sqlFileName = targetSqlFilePath.getFileName().toString();
        if (!targetSqlFilePath.getParent().equals(migrationsDir)
                || !SQL_FILE_NAME_PATTERN.matcher(sqlFileName).matches())
            throw new MigrationException(
                    VALIDATION_FAILED,
                    "Misnamed migration "
                            + zipEntry.getName()
                            + ": expected migrations/V<version>__<description>.sql or"
                            + " migrations/R__<description>.sql");
    }
}
