package uk.gov.companieshouse.addresslookup.lambda.download.transfer;

/**
 * The time guard stopped the run before a file. Not a failure: the file and the files after it
 * are left for the next run, and the run returns IN_PROGRESS. It is checked, because
 * DownloadService must always handle it.
 */
final class TimeGuardStop extends Exception {
    static final String LAST_ERROR = "Time guard: not enough time left";

    private final long remainingMillis;
    private final long requiredMillis;

    TimeGuardStop(long remainingMillis, long requiredMillis) {
        super(LAST_ERROR, null, false, false);
        this.remainingMillis = remainingMillis;
        this.requiredMillis = requiredMillis;
    }

    long remainingMillis() {
        return remainingMillis;
    }

    long requiredMillis() {
        return requiredMillis;
    }
}
