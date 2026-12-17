package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class FullLoadConfigTest {

    @Test
    void environmentDefaultsToTenMinutesPerUnitAndThirtySecondsOfMargin() {
        var config = FullLoadConfig.fromEnv(Map.of("LANDING_BUCKET", "landing", "AWS_REGION", "eu-west-2"));

        assertEquals("landing", config.landingBucket());
        assertEquals("eu-west-2", config.region());
        assertFalse(config.allowFullLoad());
        assertEquals(600_000, config.unitBudgetMillis());
        assertEquals(30_000, config.statementMarginMillis());
    }

    @Test
    void environmentOverridesAreReadInSeconds() {
        var config = FullLoadConfig.fromEnv(Map.of(
                "LANDING_BUCKET", "landing",
                "AWS_REGION", "eu-west-2",
                "ALLOW_FULL_LOAD", "true",
                "FULL_UNIT_BUDGET_SECONDS", "120",
                "FULL_STATEMENT_MARGIN_SECONDS", "15"));

        assertTrue(config.allowFullLoad());
        assertEquals(120_000, config.unitBudgetMillis());
        assertEquals(15_000, config.statementMarginMillis());
    }

    @Test
    void nonNumericSecondsNameTheOffendingVariable() {
        var env = Map.of("LANDING_BUCKET", "landing", "AWS_REGION", "eu-west-2", "FULL_UNIT_BUDGET_SECONDS", "ten");

        var failure = assertThrows(IllegalStateException.class, () -> FullLoadConfig.fromEnv(env));

        assertEquals("FULL_UNIT_BUDGET_SECONDS must be a whole number of seconds", failure.getMessage());
    }

    @Test
    void missingBucketRegionOrBudgetIsRejected() {
        assertEquals(
                "Missing LANDING_BUCKET",
                assertThrows(
                        IllegalStateException.class, () -> new FullLoadConfig(" ", "eu-west-2", true, 60_000, 11_000))
                        .getMessage());
        assertEquals(
                "Missing AWS_REGION",
                assertThrows(
                        IllegalStateException.class, () -> new FullLoadConfig("landing", null, true, 60_000, 11_000))
                        .getMessage());
        assertEquals(
                "FULL load time limits must be positive",
                assertThrows(
                        IllegalStateException.class, () -> new FullLoadConfig("landing", "eu-west-2", true, 0, 11_000))
                        .getMessage());
    }

    @Test
    void aBudgetThatCannotFitInsideTheRunIsRejected() {
        // At or above the 15 minute cap no unit would ever start: every invocation would report
        // INSUFFICIENT_TIME and the Supply Pipeline would loop without progress.
        var failure =
                assertThrows(
                        IllegalStateException.class,
                        () -> new FullLoadConfig("landing", "eu-west-2", true, FullLoadService.MAX_RUN_MILLIS, 11_000));

        assertEquals(
                "FULL_UNIT_BUDGET_SECONDS must leave room inside the 15 minute run limit", failure.getMessage());
    }

    @Test
    void aBudgetAtOrBelowTheStatementMarginIsRejected() {
        // The statement timeout is the remaining time minus the margin, so a budget that does not
        // exceed the margin would start units whose timeout has already expired.
        var failure =
                assertThrows(
                        IllegalStateException.class,
                        () -> new FullLoadConfig("landing", "eu-west-2", true, 11_000, 11_000));

        assertEquals(
                "FULL_UNIT_BUDGET_SECONDS must exceed FULL_STATEMENT_MARGIN_SECONDS", failure.getMessage());
    }
}
