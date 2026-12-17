package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import static uk.gov.companieshouse.addresslookup.dboperation.fullload.HaltReason.CSV_NOT_FOUND;
import static uk.gov.companieshouse.addresslookup.dboperation.fullload.HaltReason.MANIFEST_NOT_FOUND;
import static uk.gov.companieshouse.addresslookup.dboperation.fullload.HaltReason.SCAN_IN_PROGRESS;
import static uk.gov.companieshouse.addresslookup.dboperation.fullload.HaltReason.SCAN_NOT_CLEAN;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Checks that the Landing files of one FULL load version are present and tagged clean by the
 * GuardDuty malware scan, because aws_s3 cannot read object tags.
 */
final class LandingScanGate {
    private final LandingSource landing;
    private final String bucket;

    LandingScanGate(LandingSource landing, String bucket) {
        this.landing = landing;
        this.bucket = bucket;
    }

    /**
     * Lists the keys under {@code prefix}, checks the manifest and {@code requiredCsvKeys} are there,
     * and reads the scan tag of the manifest and of every CSV. Empty when all are clean.
     */
    Optional<FullLoadHalt> scan(String prefix, String manifestKey, List<String> requiredCsvKeys) {
        List<String> keys = landing.listKeys(bucket, prefix);
        if (!keys.contains(manifestKey))
            return Optional.of(new FullLoadHalt(MANIFEST_NOT_FOUND, manifestKey));
        Optional<String> missingCsv = requiredCsvKeys.stream().filter(k -> !keys.contains(k)).findFirst();
        if (missingCsv.isPresent())
            return Optional.of(new FullLoadHalt(CSV_NOT_FOUND, missingCsv.get()));
        List<String> notClean = new ArrayList<>();
        List<String> untagged = new ArrayList<>();
        // Every tag is read so that the result lists all the not-clean keys, not just the first.
        Stream.concat(Stream.of(manifestKey), keys.stream().filter(k -> k.endsWith(".csv")))
                .forEach(
                        key -> {
                            var status = landing.scanStatus(bucket, key);
                            if (status.isEmpty())
                                untagged.add(key);
                            else if (!LandingSource.CLEAN.equals(status.get()))
                                notClean.add(key);
                        });
        if (!notClean.isEmpty())
            return Optional.of(
                    new FullLoadHalt(SCAN_NOT_CLEAN, "Malware scan did not find NO_THREATS_FOUND", notClean));
        if (!untagged.isEmpty())
            return Optional.of(
                    new FullLoadHalt(SCAN_IN_PROGRESS, "Waiting for the malware scan", untagged));
        return Optional.empty();
    }
}
