package uk.gov.companieshouse.addresslookup.lambda.extraction.service;

import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.ExtractionResult.Status.NEEDS_ATTENTION;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.STATUS;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.UNPACKED;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.ArchiveValidationException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.CsvHeaderException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.MissingPrimaryCsvException;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/** Builds {@link ExtractionResult}s from unpack state, including rejection outcomes. */
final class ExtractionResults {
    private static final Logger LOG = LoggerFactory.getLogger(ExtractionResults.class.getName());

    private ExtractionResults() {}

    static ExtractionResult of(
            ExtractionResult.Status status,
            String version,
            JsonNode entries,
            ExtractionResult.Failure failure) {
        int done = 0;
        for (var entry : entries.properties()) {
            if (UNPACKED.equals(entry.getValue().path(STATUS).asText()))
                done++;
        }
        return new ExtractionResult(
                status,
                "FULL",
                version,
                done,
                entries.size() - done,
                failure == null ? List.of() : List.of(failure));
    }

    static ExtractionResult scanRejected(
            String version, JsonNode entries, String key, String scan) {
        String code = "THREATS_FOUND".equals(scan) ? "THREATS_FOUND" : "SCAN_INCONCLUSIVE";
        LOG.error(
                "FULL file scan requires attention",
                Map.of("key", key, "scan_status", scan, "reason_code", code));
        return of(NEEDS_ATTENTION, version, entries, new ExtractionResult.Failure(key, code));
    }

    static ExtractionResult rejected(
            String version, JsonNode entries, String key, IOException cause) {
        String code = rejectionCode(cause);
        LOG.error("FULL file rejected", cause, Map.of("key", key, "reason_code", code));
        return of(NEEDS_ATTENTION, version, entries, new ExtractionResult.Failure(key, code));
    }

    private static String rejectionCode(IOException cause) {
        return switch (cause) {
            case CsvHeaderException _ -> "CSV_HEADER_MISMATCH";
            case MissingPrimaryCsvException _ -> "MISSING_PRIMARY_CSV";
            case ArchiveValidationException _ -> "ARCHIVE_VALIDATION_FAILED";
            case ZipException _ -> "INVALID_ZIP";
            default -> throw new IllegalArgumentException("Unexpected file rejection", cause);
        };
    }
}
