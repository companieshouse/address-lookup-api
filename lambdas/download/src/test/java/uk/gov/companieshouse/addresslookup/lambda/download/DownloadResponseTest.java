package uk.gov.companieshouse.addresslookup.lambda.download;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport;
import uk.gov.companieshouse.release.model.SupplyType;
import java.util.List;

public class DownloadResponseTest {
    @Test
    void testDownloadResponse() {
        final DownloadResponse.Status STATUS = DownloadResponse.Status.IN_PROGRESS;
        final SupplyType MODE = SupplyType.FULL;
        final String FEED = "MONTHLY";
        final DownloadResponse.Version VERSION = new DownloadResponse.Version("26094", "158437");
        final int FILES_DONE = 3;
        final int FILES_REMAINING = 2;
        final List<DownloadResponse.FailedFile> FAILED_FILES =
                List.of(
                        new DownloadResponse.FailedFile("failed_1.json", false, "HTTP 500"),
                        new DownloadResponse.FailedFile("failed_2.json", false, "Not started"));

        DownloadResponse downloadResponse = new DownloadResponse(STATUS, MODE, FEED, null, VERSION,
                FILES_DONE, FILES_REMAINING, FAILED_FILES);

        assertEquals(STATUS, downloadResponse.status());
        assertEquals(MODE, downloadResponse.mode());
        assertEquals(FEED, downloadResponse.feed());
        assertNull(downloadResponse.reason());
        assertEquals(VERSION, downloadResponse.version());
        assertEquals(FILES_DONE, downloadResponse.filesDone());
        assertEquals(FILES_REMAINING, downloadResponse.filesRemaining());
        assertEquals(FAILED_FILES, downloadResponse.failed());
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
