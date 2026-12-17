package uk.gov.companieshouse.addresslookup.dboperation.migration;

import static uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException.Code.BUNDLE_CHECKSUM_MISMATCH;
import static uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException.Code.DATABASE_UNAVAILABLE;
import static uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException.Code.REPAIR_DISABLED;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import software.amazon.awssdk.services.s3.S3Client;
import uk.gov.companieshouse.addresslookup.dboperation.bundle.BundleSource;
import uk.gov.companieshouse.addresslookup.dboperation.bundle.S3BundleSource;
import uk.gov.companieshouse.addresslookup.dboperation.bundle.SnapshotZipExtractor;
import uk.gov.companieshouse.addresslookup.dboperation.connection.ConnectionFactory;
import uk.gov.companieshouse.addresslookup.dboperation.credentials.DatabaseCredentials;
import uk.gov.companieshouse.addresslookup.dboperation.credentials.DbCredentialsSource;
import uk.gov.companieshouse.addresslookup.dboperation.flyway.Command;
import uk.gov.companieshouse.addresslookup.dboperation.flyway.FlywayRunner;
import uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/** Fetch the pinned snapshot, resolve credentials, run one Flyway command, report what happened. */
public final class MigrationService {
    private static final Logger LOG = LoggerFactory.getLogger(MigrationService.class.getName());
    private static final int DB_CONNECTION_VALID_TIMEOUT_SECONDS = 5;

    private final MigrationConfig migrationConfig;
    private final BundleSource s3BundlesSource;
    private final DbCredentialsSource dbCredentialsSource;
    private final ConnectionFactory dbConnectionFactory;
    private final FlywayRunner flywayRunner;

    MigrationService(
            MigrationConfig migrationConfig,
            BundleSource s3BundlesSource,
            DbCredentialsSource dbCredentialsSource,
            ConnectionFactory dbConnectionFactory,
            FlywayRunner flywayRunner) {
        this.migrationConfig = migrationConfig;
        this.s3BundlesSource = s3BundlesSource;
        this.dbCredentialsSource = dbCredentialsSource;
        this.dbConnectionFactory = dbConnectionFactory;
        this.flywayRunner = flywayRunner;
    }

    public static MigrationService create(
            MigrationConfig migrationConfig,
            S3Client s3,
            DbCredentialsSource dbCredentialsSource,
            ConnectionFactory dbConnectionFactory) {
        return new MigrationService(
                migrationConfig, new S3BundleSource(s3), dbCredentialsSource, dbConnectionFactory, new FlywayRunner());
    }

    public MigrationOutcome handle(MigrationRequest request) {
        // Validation: everything that can fail before the database is touched.
        validateRepairAllowed(request);
        long started = System.nanoTime();
        Path tempWorkDir = TempWorkDirs.create();
        try {
            SnapshotZipExtractor.ExtractedSnapshot extractedSqlFiles =
                    extractSnapshotZipFile(request, tempWorkDir);
            LOG.info(
                    "Extracted snapshot",
                    Map.of(
                            "bytes", extractedSqlFiles.copiedZipFileBytes(),
                            "sqlFileCount", extractedSqlFiles.sqlFileCount()));
            validateChecksum(request, extractedSqlFiles);
            LOG.info(
                    "Snapshot checksum verified",
                    Map.of("sha256", extractedSqlFiles.zipFileSha256()));

            // Execution: connect and run the single Flyway command.
            FlywayRunner.Outcome flywayResult = executeFlywayCommand(request, extractedSqlFiles);
            return new MigrationOutcome(
                    request,
                    migrationConfig.snapshotBucket(),
                    extractedSqlFiles,
                    flywayResult,
                    Duration.ofNanos(System.nanoTime() - started).toMillis());
        } finally {
            TempWorkDirs.deleteQuietly(tempWorkDir);
        }
    }

    private void validateRepairAllowed(MigrationRequest request) {
        if (request.command() == Command.REPAIR && !migrationConfig.allowRepair())
            throw new MigrationException(
                    REPAIR_DISABLED,
                    "Repair is disabled for this environment. Set ALLOW_REPAIR=true to enable it.");
    }

    /** Download the pinned object version and extract it safely into the work directory. */
    private SnapshotZipExtractor.ExtractedSnapshot extractSnapshotZipFile(
            MigrationRequest request, Path tempWorkDir) {
        try (InputStream inputStreamZipFile =
                s3BundlesSource.open(
                        migrationConfig.snapshotBucket(), request.key(), request.versionId())) {
            return SnapshotZipExtractor.copyAndExtract(
                    inputStreamZipFile,
                    tempWorkDir,
                    migrationConfig.maxBundleBytes(),
                    migrationConfig.maxBundleEntries());
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read snapshot", e);
        }
    }

    /** The bytes must be the ones the pipeline gathered from the tagged commit. */
    private void validateChecksum(
            MigrationRequest request, SnapshotZipExtractor.ExtractedSnapshot extractedSqlFiles) {
        if (!extractedSqlFiles.zipFileSha256().equals(request.sha256()))
            throw new MigrationException(
                    BUNDLE_CHECKSUM_MISMATCH,
                    request.key()
                            + " has SHA-256 "
                            + extractedSqlFiles.zipFileSha256()
                            + ", expected "
                            + request.sha256());
    }

    // ---- Flyway execution ----
    private FlywayRunner.Outcome executeFlywayCommand(
            MigrationRequest request, SnapshotZipExtractor.ExtractedSnapshot extractedSqlFiles) {
        DatabaseCredentials dbCredentials =
                dbCredentialsSource.get(migrationConfig.dbCredentialsParameterPath());
        LOG.info("Connecting to the database");
        validateDbConnectionAvailable(dbCredentials);
        LOG.info(
                "Database connection is valid, running Flyway",
                Map.of(
                        "command",
                        request.command().wireName(),
                        "lockTimeout",
                        migrationConfig.lockTimeout()));
        return flywayRunner.run(
                request.command(),
                extractedSqlFiles.migrations(),
                () -> dbConnectionFactory.open(dbCredentials),
                migrationConfig.lockTimeout());
    }

    /**
     * Open and close a probe connection so that a connection failure is reported as
     * DATABASE_UNAVAILABLE before Flyway starts.
     */
    private void validateDbConnectionAvailable(DatabaseCredentials dbCredentials) {
        try (var dbConnection = dbConnectionFactory.open(dbCredentials)) {
            if (!dbConnection.isValid(DB_CONNECTION_VALID_TIMEOUT_SECONDS))
                throw new MigrationException(
                        DATABASE_UNAVAILABLE, "Database connection is not valid");
        } catch (SQLException _) {
            // The connection opened successfully, so a failure while validating or closing it does
            // not matter.
        }
    }
}
