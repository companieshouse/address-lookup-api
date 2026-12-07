package uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;
import static uk.gov.companieshouse.release.model.DatasetCatalog.extractionHeader;

import com.amazonaws.services.lambda.runtime.Context;
import java.io.IOException;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import software.amazon.awssdk.services.s3.S3Client;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.MissingPrimaryCsvException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.MemberCheckpoint;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.ExtractionProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.ReleaseStore;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.StreamingS3;

/** Validates a Landing ZIP and unpacks its members under the dataset extraction policy. */
public final class ZipExtractor {
    private final S3Client s3;

    public ZipExtractor(S3Client s3) {
        this.s3 = s3;
    }

    public void extract(
            ZipTask task,
            ExtractionProperties.DatasetPolicy policy,
            Context context,
            List<String> outputs,
            List<String> skipped,
            MemberCheckpoint checkpoint)
            throws IOException,
            NoSuchAlgorithmException,
            StreamingS3.ChecksumMismatchException,
            StreamingS3.ExistingObjectVerificationException {
        String dataset = task.dataset();
        String expectedHeader = extractionHeader(dataset);
        try (var channel =
                new S3ZipChannel(s3, task.bucket(), task.sourceKey(), task.sourceVersion());
                var zip = ZipArchiveValidator.open(channel, policy.maxEntries())) {
            var entries = ZipArchiveValidator.sortedEntries(zip, policy);
            var names = ZipArchiveValidator.validate(channel, zip, entries, dataset, policy);
            var processor =
                    new ZipMemberProcessor(
                            s3,
                            channel,
                            zip,
                            new PriorMemberResolver(new ReleaseStore(s3), task.bucket(), checkpoint),
                            task,
                            context,
                            checkpoint,
                            policy.maxExtractedBytes(),
                            expectedHeader);
            boolean primary = false;
            for (var entry : entries) {
                EntryAction action = EntryAction.of(entry.getName(), dataset, policy);
                processor.process(entry, action, outputs, skipped);
                if (action == EntryAction.LOAD)
                    primary = true;
            }
            check(primary, () -> new MissingPrimaryCsvException("CSV_NOT_FOUND"));
            check(names.equals(checkpoint.names()), "FULL ZIP member checkpoint does not match archive");
        }
    }
}
