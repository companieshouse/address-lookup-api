package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import static uk.gov.companieshouse.addresslookup.dboperation.fullload.HaltReason.INSUFFICIENT_TIME;
import static uk.gov.companieshouse.addresslookup.dboperation.fullload.HaltReason.RELEASE_LOCKED;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadDatabase.Unit;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadDatabase.UnitFailedException;
import uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/**
 * Runs one FULL load unit against the database, with a statement timeout below the time left in the
 * run. Maps an expected unit failure to a {@link FullLoadHalt}; anything else fails the invocation.
 */
final class FullLoadUnitRunner {
    private static final Logger LOG = LoggerFactory.getLogger(FullLoadUnitRunner.class.getName());

    private final FullLoadConfig config;

    FullLoadUnitRunner(FullLoadConfig config) {
        this.config = config;
    }

    /**
     * Runs {@code call}, the procedure call of {@code unit}, if enough of the run is left to start it.
     * Empty on success, otherwise why it did not start or how it failed in an expected way.
     */
    Optional<FullLoadHalt> runInTime(UnitId unit, Unit call, FullLoadDatabase db, LongSupplier remainingMillis) {
        return outOfTime(unit, remainingMillis).or(() -> run(call, db, remainingMillis));
    }

    private Optional<FullLoadHalt> run(Unit unit, FullLoadDatabase db, LongSupplier remainingMillis) {
        Duration statementTimeout = Duration.ofMillis(remainingMillis.getAsLong() - config.statementMarginMillis());
        try {
            db.run(unit, statementTimeout);
            return Optional.empty();
        } catch (UnitFailedException e) {
            String state = String.valueOf(e.sqlState());
            HaltReason reason = HaltReason.ofSqlState(state).orElse(null);
            if (reason == RELEASE_LOCKED)
                LOG.info("FULL load unit waiting for the release lock", Map.of("unit", unit.procedure()));
            else
                LOG.error("FULL load unit failed", Map.of("unit", unit.procedure(), "sqlState", state));
            if (reason == null)
                throw new MigrationException(
                        MigrationException.Code.FULL_LOAD_FAILED,
                        unit.procedure() + " failed (SQLState " + state + "): " + e.getMessage(),
                        e);
            return Optional.of(new FullLoadHalt(reason, e.getMessage()));
        }
    }

    /** A unit starts only if the time left exceeds its budget; the next invocation starts it fresh. */
    private Optional<FullLoadHalt> outOfTime(UnitId unit, LongSupplier remainingMillis) {
        if (remainingMillis.getAsLong() > config.unitBudgetMillis())
            return Optional.empty();
        return Optional.of(
                new FullLoadHalt(INSUFFICIENT_TIME, "Too little of this run is left to start " + unit.wireName()));
    }
}
