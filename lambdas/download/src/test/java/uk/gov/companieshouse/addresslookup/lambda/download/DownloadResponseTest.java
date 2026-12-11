package uk.gov.companieshouse.addresslookup.lambda.download;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse;
import uk.gov.companieshouse.release.model.SupplyType;
import java.util.List;

public class DownloadResponseTest {
    @Test
    void testDownloadResponse() {
        final DownloadResponse.Status STATUS = DownloadResponse.Status.IN_PROGRESS;
        final SupplyType MODE = SupplyType.FULL;
        final String VERSION = "12345";
        final int FILES_DONE = 3;
        final int FILES_REMAINING = 2;
        final List<String> FAILED_FILES = List.of("failed_1.json", "failed_2.json");

        DownloadResponse downloadResponse = new DownloadResponse(STATUS, MODE, VERSION,
                FILES_DONE, FILES_REMAINING, FAILED_FILES);

        assertEquals(STATUS, downloadResponse.status());
        assertEquals(MODE, downloadResponse.mode());
        assertEquals(VERSION, downloadResponse.version());
        assertEquals(FILES_DONE, downloadResponse.filesDone());
        assertEquals(FILES_REMAINING, downloadResponse.filesRemaining());
        assertEquals(FAILED_FILES, downloadResponse.failed());
    }
}
