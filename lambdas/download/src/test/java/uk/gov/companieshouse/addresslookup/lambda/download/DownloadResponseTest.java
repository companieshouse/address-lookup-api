package uk.gov.companieshouse.addresslookup.lambda.download;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport;
import uk.gov.companieshouse.release.model.SupplyType;

class DownloadResponseTest {
    @Test
    void testDownloadResponse() {
        final DownloadResponse.Status status = DownloadResponse.Status.IN_PROGRESS;
        final SupplyType mode = SupplyType.FULL;
        final String FEED = "MONTHLY";
        final DownloadResponse.Version version = new DownloadResponse.Version("26094", "158437");
        final int FILES_DONE = 3;
        final int FILES_REMAINING = 2;
        final List<DownloadResponse.FailedFile> failedFiles =
                List.of(
                        new DownloadResponse.FailedFile("failed_1.json", false, "HTTP 500"),
                        new DownloadResponse.FailedFile("failed_2.json", false, "Not started"));

        DownloadResponse downloadResponse = new DownloadResponse(status, mode, FEED, null, version,
                FILES_DONE, FILES_REMAINING, failedFiles);

        assertEquals(status, downloadResponse.status());
        assertEquals(mode, downloadResponse.mode());
        assertEquals(FEED, downloadResponse.feed());
        assertNull(downloadResponse.reason());
        assertEquals(version, downloadResponse.version());
        assertEquals(FILES_DONE, downloadResponse.filesDone());
        assertEquals(FILES_REMAINING, downloadResponse.filesRemaining());
        assertEquals(failedFiles, downloadResponse.failed());
    }

    @Test
    void serialisesWithTheFieldNamesOfTheTicketSample() throws Exception {
        DownloadResponse downloadResponse =
                new DownloadResponse(
                        DownloadResponse.Status.NEEDS_ATTENTION,
                        SupplyType.FULL,
                        "MONTHLY",
                        "DOWNLOAD_FAILED",
                        new DownloadResponse.Version("26094", "158437"),
                        10,
                        2,
                        List.of(
                                new DownloadResponse.FailedFile(
                                        "add_isl_royalmailaddress.zip", true, "HTTP 404"),
                                new DownloadResponse.FailedFile(
                                        "add_isl_royalmailaddress_orderSummary.json",
                                        false,
                                        "Not started")));

        // The v3 sample for a listed file that returned 404.
        assertEquals(
                RuntimeSupport.JSON.readTree(
                        """
                                {"status":"NEEDS_ATTENTION","mode":"FULL","feed":"MONTHLY",\
                                "reason":"DOWNLOAD_FAILED",\
                                "version":{"data_package":"26094","version_id":"158437"},\
                                "filesDone":10,"filesRemaining":2,"failed":[\
                                {"file":"add_isl_royalmailaddress.zip","needsAttention":true,\
                                "lastError":"HTTP 404"},\
                                {"file":"add_isl_royalmailaddress_orderSummary.json",\
                                "needsAttention":false,"lastError":"Not started"}]}"""),
                RuntimeSupport.JSON.valueToTree(downloadResponse));
    }
}
