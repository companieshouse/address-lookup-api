package uk.gov.companieshouse.addresslookup.lambda.download.transfer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse.FailedFile;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse.Status;

class RunReportTest {
    private static final FailedFile NEEDS_ATTENTION_FILE = new FailedFile("a.zip", true, "CHECKSUM_MISMATCH");
    private static final FailedFile TRANSIENT_FILE = new FailedFile("b.zip", false, "HTTP 503");

    @Test
    void aRunWithOnlyDoneFilesHasNoFailureStatus() {
        var report = new RunReport();
        report.fileDone();
        report.fileDone();

        assertEquals(2, report.filesDone());
        assertEquals(Optional.empty(), report.failureStatus());
        assertEquals(List.of(), report.failedFiles());
    }

    @Test
    void needsAttentionWinsOverALaterTransientFailure() {
        var report = new RunReport();
        report.failed(NEEDS_ATTENTION_FILE, Status.NEEDS_ATTENTION, false);
        report.failed(TRANSIENT_FILE, Status.IN_PROGRESS, false);

        assertEquals(Optional.of(Status.NEEDS_ATTENTION), report.failureStatus());
        assertEquals(List.of(NEEDS_ATTENTION_FILE, TRANSIENT_FILE), report.failedFiles());
        assertFalse(report.stopped());
    }

    @Test
    void anInterruptedFailureStopsTheRun() {
        var report = new RunReport();
        report.failed(TRANSIENT_FILE, Status.IN_PROGRESS, true);

        assertTrue(report.stopped());
    }

    @Test
    void theTimeGuardStopsTheRunInProgressAndRecordsTheFile() {
        var report = new RunReport();
        report.stoppedByTimeGuard("c.zip");
        report.notStarted("c_orderSummary.json");

        assertTrue(report.stopped());
        assertEquals(Optional.of(Status.IN_PROGRESS), report.failureStatus());
        assertEquals(
                List.of(
                        new FailedFile("c.zip", false, TimeGuardStop.LAST_ERROR),
                        new FailedFile("c_orderSummary.json", false, RunReport.NOT_STARTED)),
                report.failedFiles());
    }
}
