package uk.gov.companieshouse.addresslookup.lambda.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;

/** The result contract the metric filter and alarm read: status, reason, dataset and counts. */
class UploadResultTest {
    @Test
    void appliedCarriesTheReleaseCount() {
        var result = UploadResult.applied(2, 900);

        assertEquals(UploadResult.Status.APPLIED, result.status());
        assertEquals(2, result.applied());
        assertNull(result.reason());
        assertNull(result.detail());
        assertEquals(900, result.durationMs());
    }

    @Test
    void waitingCarriesHowManyReleasesWereAlreadyApplied() {
        var result = UploadResult.waiting(1, "not ready", 900);

        assertEquals(UploadResult.Status.WAITING, result.status());
        assertEquals(1, result.applied());
        assertEquals("not ready", result.detail());
    }

    @Test
    void nothingToDoIsHealthyAndAppliesNothing() {
        var result = UploadResult.nothingToDo(50);

        assertEquals(UploadResult.Status.NOTHING_TO_DO, result.status());
        assertEquals(0, result.applied());
    }

    @Test
    void needsAttentionCarriesTheReasonDatasetAndReleasesAlreadyApplied() {
        var result =
                UploadResult.needsAttention(2, ReasonCode.INVALID_COU, "add_gb_builtaddress", "row 3", 75);

        assertEquals(UploadResult.Status.NEEDS_ATTENTION, result.status());
        assertEquals(2, result.applied());
        assertEquals(ReasonCode.INVALID_COU, result.reason());
        assertEquals("add_gb_builtaddress", result.dataset());
        assertEquals("row 3", result.detail());
    }
}
