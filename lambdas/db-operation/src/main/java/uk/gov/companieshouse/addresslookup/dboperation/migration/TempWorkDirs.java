package uk.gov.companieshouse.addresslookup.dboperation.migration;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/**
 * The temporary work directory one invocation extracts its snapshot into. Warm execution
 * environments reuse /tmp, so it is always cleaned up.
 */
final class TempWorkDirs {
    private static final Logger LOG = LoggerFactory.getLogger(TempWorkDirs.class.getName());

    private TempWorkDirs() {}

    /** Creates a directory only the owner may read, write or enter. */
    static Path create() {
        FileAttribute<Set<PosixFilePermission>> ownerOnlyPermissions =
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        try {
            return Files.createTempDirectory("db-operation-", ownerOnlyPermissions);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Best effort: the directory name is unique per invocation. */
    static void deleteQuietly(Path tempWorkDir) {
        try (var paths = Files.walk(tempWorkDir)) {
            // Delete children before their parent directories.
            paths.sorted(Comparator.reverseOrder()).forEach(TempWorkDirs::deletePathQuietly);
        } catch (IOException _) {
            // Best effort: the directory name is unique per invocation.
        }
        LOG.debug("Deleted temporary work directory", Map.of("path", tempWorkDir.toString()));
    }

    /**
     * Deletes one file or empty directory. A failure must not stop the remaining paths being
     * deleted.
     */
    private static void deletePathQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException _) {
            // Best effort: the directory name is unique per invocation.
        }
    }
}
