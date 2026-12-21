package uk.gov.companieshouse.addresslookup.lambda.download.transfer;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import uk.gov.companieshouse.addresslookup.lambda.download.failure.RunFailure;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse.FailedFile;
import uk.gov.companieshouse.addresslookup.lambda.download.model.DownloadResponse.Status;

/**
 * Collects the outcome of each file in one run: the files done, the files not done, and the most
 * urgent failure status. Once the run is stopped, no more files are started.
 */
final class RunReport {
    static final String NOT_STARTED = "Not started";

    private final List<FailedFile> failed = new ArrayList<>();
    private int filesDone;
    private Status failureStatus;
    private boolean stopped;

    void fileDone() {
        filesDone++;
    }

    void notStarted(String fileName) {
        failed.add(new FailedFile(fileName, false, NOT_STARTED));
    }

    /** The time guard stopped the run before {@code fileName}. Not a failure: the run is IN_PROGRESS. */
    void stoppedByTimeGuard(String fileName) {
        failed.add(new FailedFile(fileName, false, TimeGuardStop.LAST_ERROR));
        failureStatus = RunFailure.moreUrgent(failureStatus, Status.IN_PROGRESS);
        stopped = true;
    }

    /** A failed file does not stop the run, unless the run is being stopped (interrupted). */
    void failed(FailedFile file, Status status, boolean runStopping) {
        failed.add(file);
        failureStatus = RunFailure.moreUrgent(failureStatus, status);
        stopped = runStopping;
    }

    boolean stopped() {
        return stopped;
    }

    int filesDone() {
        return filesDone;
    }

    /** Empty when every file is done. */
    Optional<Status> failureStatus() {
        return Optional.ofNullable(failureStatus);
    }

    List<FailedFile> failedFiles() {
        return List.copyOf(failed);
    }
}
