package uk.gov.companieshouse.addresslookup.dboperation.flyway;

import static uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException.Code.MIGRATION_FAILED;
import static uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException.Code.VALIDATION_FAILED;

import java.io.PrintWriter;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.api.exception.FlywayValidateException;
import org.flywaydb.core.api.output.RepairResult;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/**
 * Thin wrapper over the Flyway Community API. Flyway's lock on its schema history table serialises
 * concurrent runs, and each migration script runs in its own transaction.
 */
public final class FlywayRunner {
    private static final Logger LOG = LoggerFactory.getLogger(FlywayRunner.class.getName());

    /**
     * Migrations are named by their script file, e.g. {@code V2026.003__create_tables.sql}. {@code
     * latestAppliedSchemaVersion} is the schema version after the command ran (null on an empty
     * database). {@code repairActions} is the description of what Flyway did during a repair, such
     * as aligning checksums.
     */
    public record Outcome(
            String latestAppliedSchemaVersion,
            List<String> pendingScriptFileNames,
            List<String> appliedScriptFileNames,
            List<String> repairedScriptFileNames,
            List<String> repairActions) {}

    public Outcome run(
            Command command,
            Path migrationsDir,
            Supplier<Connection> dbConnectionSupplier,
            String lockTimeout) {
        Flyway flyway = configureFlyway(command, migrationsDir, dbConnectionSupplier, lockTimeout);
        LOG.info(
                "Flyway using migrations",
                Map.of("command", command.wireName(), "migrationsDir", migrationsDir.toString()));
        try {
            Outcome outcome = executeFlywayCommand(command, flyway);
            LOG.info(
                    "Flyway finished",
                    Map.of(
                            "command", command.wireName(),
                            "schemaVersion", String.valueOf(outcome.latestAppliedSchemaVersion())));
            return outcome;
        } catch (FlywayValidateException e) {
            throw new MigrationException(VALIDATION_FAILED, e.getMessage(), e);
        } catch (FlywayException e) {
            throw mapFlywayException(e);
        }
    }

    private static Flyway configureFlyway(
            Command command,
            Path migrationsDir,
            Supplier<Connection> dbConnectionSupplier,
            String lockTimeout) {
        FluentConfiguration configuration =
                Flyway.configure(FlywayRunner.class.getClassLoader())
                        .dataSource(new FactoryDataSource(dbConnectionSupplier))
                        .locations("filesystem:" + migrationsDir.toAbsolutePath())
                        .failOnMissingLocations(true)
                        // Flyway silently skips files it cannot parse as migrations. Fail instead.
                        .validateMigrationNaming(true)
                        .cleanDisabled(true)
                        .baselineOnMigrate(false)
                        .outOfOrder(false)
                        .connectRetries(0)
                        .initSql("SET lock_timeout = '" + lockTimeout + "'")
                        // The validate command checks only what has been applied, so pending
                        // migrations are not an error.
                        .ignoreMigrationPatterns(
                                command == Command.VALIDATE ? "*:pending" : "*:future");
        // By default, Flyway holds its lock inside a transaction that stays open for the whole
        // migration. CREATE INDEX CONCURRENTLY must wait for every older open transaction to finish,
        // so it would wait for Flyway's own lock transaction, which in turn waits for the migration.
        // Use a session-level lock instead, so there is no long-running transaction to wait for.
        // Concurrent runs are still serialised by the lock.
        configuration
                .getConfigurationExtension(PostgreSQLConfigurationExtension.class)
                .setTransactionalLock(false);
        return configuration.load();
    }

    /**
     * The connection supplier throws a MigrationException when it cannot connect to the database.
     * Flyway wraps that exception inside a FlywayException, so the original error would be hidden.
     * Walk the cause chain to find it and rethrow it, so the caller sees its own error code instead
     * of a generic MIGRATION_FAILED.
     */
    private static MigrationException mapFlywayException(FlywayException e) {
        for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause())
            if (cause instanceof MigrationException m)
                return m;
        return new MigrationException(MIGRATION_FAILED, e.getMessage(), e);
    }

    private static Outcome executeFlywayCommand(Command command, Flyway flyway) {
        return switch (command) {
            case INFO -> pendingOutcome(flyway);
            case VALIDATE -> {
                var validateResult = flyway.validateWithResult();
                if (!validateResult.validationSuccessful)
                    throw new MigrationException(VALIDATION_FAILED, validateResult.getAllErrorMessages());
                yield pendingOutcome(flyway);
            }
            case MIGRATE -> {
                var appliedScriptFileNames = flyway.migrate().migrations.stream()
                        .map(appliedMigration -> scriptFileName(appliedMigration.filepath))
                        .toList();
                yield new Outcome(currentSchemaVersion(flyway), List.of(), appliedScriptFileNames, List.of(), List.of());
            }
            case REPAIR -> {
                var repairResult = flyway.repair();
                yield new Outcome(
                        currentSchemaVersion(flyway),
                        List.of(),
                        List.of(),
                        repairedScriptFileNames(repairResult),
                        repairActions(repairResult));
            }
        };
    }

    /** The outcome of a command that changes nothing: the current version and what is pending. */
    private static Outcome pendingOutcome(Flyway flyway) {
        var migrationInfoService = flyway.info();
        return new Outcome(
                schemaVersion(migrationInfoService.current()),
                Arrays.stream(migrationInfoService.pending()).map(MigrationInfo::getScript).toList(),
                List.of(),
                List.of(),
                List.of());
    }

    private static String currentSchemaVersion(Flyway flyway) {
        return schemaVersion(flyway.info().current());
    }

    /** Returns null when no migration has been applied yet, for example on an empty database. */
    private static String schemaVersion(MigrationInfo latestAppliedMigration) {
        return latestAppliedMigration == null || latestAppliedMigration.getVersion() == null
                ? null
                : latestAppliedMigration.getVersion().getVersion();
    }

    /**
     * Returns the script file names of the migrations that the repair removed, deleted or aligned.
     * An entry without a file path, such as a failed migration that only exists in the schema
     * history, is left out. Use {@link #repairActions} to see that something happened to such an
     * entry.
     */
    private static List<String> repairedScriptFileNames(RepairResult repairResult) {
        return Stream.of(
                repairResult.migrationsRemoved,
                repairResult.migrationsDeleted,
                repairResult.migrationsAligned)
                .filter(Objects::nonNull)
                .flatMap(List::stream)
                .map(repairedMigration -> repairedMigration.filepath)
                .filter(Objects::nonNull)
                .map(FlywayRunner::scriptFileName)
                .distinct()
                .toList();
    }

    /** What Flyway did during the repair, or an empty list when it did nothing. */
    private static List<String> repairActions(RepairResult repairResult) {
        return repairResult.repairActions == null ? List.of() : List.copyOf(repairResult.repairActions);
    }

    /** For example {@code V2026.004__create_address_lookup_view.sql}. */
    private static String scriptFileName(String filepath) {
        return Path.of(filepath).getFileName().toString();
    }

    /**
     * Each getConnection call opens a fresh connection, and Flyway closes every connection it
     * opens.
     */
    private record FactoryDataSource(Supplier<Connection> dbConnectionSupplier)
            implements
                DataSource {
        @Override
        public Connection getConnection() {
            return dbConnectionSupplier.get();
        }

        @Override
        public Connection getConnection(String username, String password) {
            return dbConnectionSupplier.get();
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {
            // Intentionally empty because Flyway does not use the data source log writer
        }

        @Override
        public void setLoginTimeout(int seconds) {
            // Intentionally empty because the connection supplier decides the connect timeout
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public java.util.logging.Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws java.sql.SQLException {
            throw new java.sql.SQLException("Not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
