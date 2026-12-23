package uk.gov.companieshouse.addresslookup.lambda.download.discovery;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.addresslookup.lambda.download.failure.NeedsAttentionException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.PermanentFailureException;
import uk.gov.companieshouse.release.model.DatasetDefault;

class PackageVersionValidatorTest {
    private static final DatasetDefault ROYAL_MAIL = new DatasetDefault("add_gb_royalmailaddress", "2.0");
    private static final DatasetDefault BUILT = new DatasetDefault("add_gb_builtaddress", "2.0");
    private static final LocalDate FROM = LocalDate.of(2026, 11, 1);
    private static final LocalDate TO = LocalDate.of(2026, 12, 1);

    private final PackageVersionValidator validator = new PackageVersionValidator(List.of(ROYAL_MAIL, BUILT));

    @Test
    void aHyphenatedFeatureNameMatchesItsDataset() {
        assertDoesNotThrow(() -> validator.verify(summary("add-gb-royalmailaddress", "2.0", FROM, TO, 0), ROYAL_MAIL));
    }

    @Test
    void anOpenStartDateIsAccepted() {
        assertDoesNotThrow(() -> validator.verify(summary("add_gb_royalmailaddress", "2.0", null, TO, 5), ROYAL_MAIL));
    }

    @Test
    void aMissingFeatureNameIsRejected() {
        var orderSummary = summary("", "2.0", FROM, TO, 5);

        var failure =
                assertThrows(IllegalArgumentException.class, () -> validator.verify(orderSummary, ROYAL_MAIL));

        assertEquals("featureName missing from Order Summary for [add_gb_royalmailaddress]", failure.getMessage());
    }

    @Test
    void anotherDatasetsFeatureNameIsRejected() {
        var orderSummary = summary("add_gb_builtaddress", "2.0", FROM, TO, 5);

        assertThrows(IllegalArgumentException.class, () -> validator.verify(orderSummary, ROYAL_MAIL));
    }

    @Test
    void anUnsupportedSchemaVersionNeedsAttention() {
        var failure =
                assertThrows(
                        NeedsAttentionException.class,
                        () -> validator.verify(summary("add_gb_royalmailaddress", "3.0", FROM, TO, 5), ROYAL_MAIL));

        assertEquals(NeedsAttentionException.UNSUPPORTED_SCHEMA_VERSION, failure.reasonCode());
        assertEquals("add_gb_royalmailaddress_orderSummary.json", failure.fileName());
    }

    @Test
    void aNegativeRecordCountIsRejected() {
        var orderSummary = summary("add_gb_royalmailaddress", "2.0", FROM, TO, -1);

        assertThrows(IllegalArgumentException.class, () -> validator.verify(orderSummary, ROYAL_MAIL));
    }

    @Test
    void anEndDateNotAfterTheStartIsRejected() {
        var orderSummary = summary("add_gb_royalmailaddress", "2.0", TO, TO, 5);

        assertThrows(IllegalArgumentException.class, () -> validator.verify(orderSummary, ROYAL_MAIL));
    }

    @Test
    void theTargetDateIsTheEndDateEverySummaryShares() throws Exception {
        var summaries = summaries(TO, TO);

        assertEquals(TO, validator.commonTargetDate(summaries));
    }

    @Test
    void differentEndDatesHaveNoCommonRelease() {
        var summaries = summaries(TO, FROM);

        var failure = assertThrows(PermanentFailureException.class, () -> validator.commonTargetDate(summaries));

        assertTrue(failure.getMessage().contains("No common contiguous release"));
    }

    @Test
    void aMissingEndDateHasNoCommonRelease() {
        var summaries = summaries(TO, null);

        assertThrows(PermanentFailureException.class, () -> validator.commonTargetDate(summaries));
    }

    private static Map<String, OrderSummary> summaries(LocalDate royalMailTo, LocalDate builtTo) {
        Map<String, OrderSummary> summaries = new HashMap<>();
        summaries.put(ROYAL_MAIL.name(), summary(ROYAL_MAIL.name(), "2.0", null, royalMailTo, 1));
        summaries.put(BUILT.name(), summary(BUILT.name(), "2.0", null, builtTo, 1));
        return summaries;
    }

    private static OrderSummary summary(
            String featureName, String schemaVersion, LocalDate from, LocalDate to, long recordCount) {
        return new OrderSummary(featureName, "EPSG:27700", schemaVersion, from, to, recordCount);
    }
}
