package uk.gov.companieshouse.addresslookup.lambda.extraction.service;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import com.amazonaws.services.lambda.runtime.Context;
import java.io.IOException;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.S3Client;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.MemberCheckpoint;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip.ZipExtractor;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip.ZipTask;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.AcquisitionProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.ExtractionProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.StreamingS3;

@Component
public final class ExtractionComponent {
    private final S3Client s3;
    private final AcquisitionProperties acquisitionProperties;
    private final ExtractionProperties extractionProperties;

    public ExtractionComponent(
            S3Client s3,
            AcquisitionProperties acquisitionProperties,
            ExtractionProperties extractionProperties) {
        this.s3 = s3;
        this.acquisitionProperties = acquisitionProperties;
        this.extractionProperties = extractionProperties;
        AcquisitionProperties.required(acquisitionProperties.controlBucket(), "CONTROL_BUCKET");
    }

    public ExtractionResult extract(Map<String, Object> event, Context context)
            throws IOException,
            NoSuchAlgorithmException,
            StreamingS3.ChecksumMismatchException,
            StreamingS3.ExistingObjectVerificationException {
        return new FullVersionExtraction(s3, acquisitionProperties, extractionProperties, this)
                .extract(FullExtractionRequest.parse(event), context);
    }

    void extractFullZip(
            ZipTask task,
            Context context,
            List<String> outputs,
            List<String> skipped,
            MemberCheckpoint checkpoint)
            throws IOException,
            NoSuchAlgorithmException,
            StreamingS3.ChecksumMismatchException,
            StreamingS3.ExistingObjectVerificationException {
        new ZipExtractor(s3)
                .extract(task, policyFor(task.dataset()), context, outputs, skipped, checkpoint);
    }

    private ExtractionProperties.DatasetPolicy policyFor(String dataset) {
        var feed = extractionProperties == null ? null : extractionProperties.monthly();
        check(feed != null && feed.datasetPolicies() != null, "Missing MONTHLY extraction policies");
        var policies =
                feed.datasetPolicies().stream().filter(policy -> dataset.equals(policy.dataset())).toList();
        check(policies.size() == 1, "Expected one FULL extraction policy for " + dataset);
        return policies.getFirst();
    }
}
