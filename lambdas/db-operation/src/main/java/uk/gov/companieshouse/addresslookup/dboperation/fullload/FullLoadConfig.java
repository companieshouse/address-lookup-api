package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import java.util.Map;

/**
 * Environment configuration of the FULL load commands, read when the first one is invoked so that
 * the Flyway commands never depend on it.
 *
 * @param unitBudgetMillis time a unit needs: it only starts when more than this is left in the run
 * @param statementMarginMillis time kept back from the run for the database to cancel an overrunning unit
 */
record FullLoadConfig(
        String landingBucket,
        String region,
        boolean allowFullLoad,
        long unitBudgetMillis,
        long statementMarginMillis) {

    private static final long DEFAULT_UNIT_BUDGET_SECONDS = 600;
    private static final long DEFAULT_STATEMENT_MARGIN_SECONDS = 30;
    private static final long MILLIS_PER_SECOND = 1000;

    /** How far the JDBC socket timeout sits above the end of the run minus the statement margin. */
    static final long SOCKET_MARGIN_MILLIS = 10_000;

    /**
     * The statement timeout must expire before the socket timeout, so that the database cancels an
     * overrunning unit and reports it. The margin has to cover the socket margin plus the whole-second
     * rounding of the JDBC socket timeout.
     */
    static final long MIN_STATEMENT_MARGIN_MILLIS = SOCKET_MARGIN_MILLIS + MILLIS_PER_SECOND;

    FullLoadConfig {
        if (landingBucket == null || landingBucket.isBlank())
            throw new IllegalStateException("Missing LANDING_BUCKET");
        if (region == null || region.isBlank())
            throw new IllegalStateException("Missing AWS_REGION");
        if (unitBudgetMillis <= 0)
            throw new IllegalStateException("FULL load time limits must be positive");
        // At or above the run cap no unit would ever start, so every invocation would report
        // INSUFFICIENT_TIME and the Supply Pipeline would loop without progress.
        if (unitBudgetMillis >= FullLoadService.MAX_RUN_MILLIS)
            throw new IllegalStateException(
                    "FULL_UNIT_BUDGET_SECONDS must leave room inside the 15 minute run limit");
        // The statement timeout is the remaining time minus the margin, so a budget that does not
        // exceed the margin would start units whose timeout has already expired.
        if (unitBudgetMillis <= statementMarginMillis)
            throw new IllegalStateException("FULL_UNIT_BUDGET_SECONDS must exceed FULL_STATEMENT_MARGIN_SECONDS");
        if (statementMarginMillis < MIN_STATEMENT_MARGIN_MILLIS)
            throw new IllegalStateException("FULL_STATEMENT_MARGIN_SECONDS must be at least "
                    + MIN_STATEMENT_MARGIN_MILLIS / MILLIS_PER_SECOND);
    }

    static FullLoadConfig fromEnv(Map<String, String> env) {
        return new FullLoadConfig(
                env.get("LANDING_BUCKET"),
                env.get("AWS_REGION"),
                Boolean.parseBoolean(env.getOrDefault("ALLOW_FULL_LOAD", "false")),
                seconds(env, "FULL_UNIT_BUDGET_SECONDS", DEFAULT_UNIT_BUDGET_SECONDS),
                seconds(env, "FULL_STATEMENT_MARGIN_SECONDS", DEFAULT_STATEMENT_MARGIN_SECONDS));
    }

    private static long seconds(Map<String, String> env, String name, long defaultValue) {
        try {
            return Long.parseLong(env.getOrDefault(name, String.valueOf(defaultValue))) * MILLIS_PER_SECOND;
        } catch (NumberFormatException e) {
            throw new IllegalStateException(name + " must be a whole number of seconds", e);
        }
    }
}
