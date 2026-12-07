package uk.gov.companieshouse.addresslookup.lambda.extraction;

import java.io.IOException;
import java.util.zip.ZipException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.ArchiveValidationException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.CsvHeaderException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.ExtractionFailureException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.MissingPrimaryCsvException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.PermanentExtractionException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.TransientExtractionException;

/** Decides whether a failure is worth retrying and wraps it in the matching exception. */
final class ExtractionFailureClassifier {
    private ExtractionFailureClassifier() {}

    static ExtractionFailureException classify(Exception e) {
        String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        String message = "extraction failed {" + reason + "}";
        return isTransient(e)
                ? new TransientExtractionException(message, e)
                : new PermanentExtractionException(message, e);
    }

    private static boolean isTransient(Exception e) {
        return switch (e) {
            // Bad input is reported as IOException but fails the same way on every retry.
            case ArchiveValidationException _,CsvHeaderException _,MissingPrimaryCsvException _,ZipException _ -> false;
            case S3Exception s3 -> s3.statusCode() >= 500 || s3.statusCode() == 429;
            case SdkClientException _,IOException _ -> true;
            default -> false;
        };
    }
}
