package uk.gov.companieshouse.addresslookup.lambda.extraction.service.manifest;

import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.COMPLETE;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.FEATURE_TYPE;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.FILES;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.MEMBERS;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.OUTPUT_KEYS;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.PENDING;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.SKIPPED;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.STATUS;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.TYPE;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.UNPACKED;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.VERSION_ID;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.required;
import static uk.gov.companieshouse.release.model.DatasetCatalog.extractionHeader;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.ReleaseStore;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;

/** A downloaded file in a FULL version, with discovery from Landing and from unpack state. */
public record InputFile(String key, String versionId, String featureType, String type) {
    public static final String ZIP = "ZIP";
    public static final String ORDER_SUMMARY = "ORDER_SUMMARY";
    public static final String ORDER_SUMMARY_SUFFIX = "_orderSummary.json";
    public static final String DOWNLOADS_PREFIX = "downloads/";
    private static final String UNEXPECTED_FULL_INPUT = "Unexpected FULL input: ";

    /** Lists the version's download files, or returns null while any required file is missing. */
    public static List<InputFile> discover(
            ReleaseStore store, String bucket, String versionPrefix, Set<String> requiredFiles) {
        var files = new ArrayList<InputFile>();
        var found = new HashSet<String>();
        String inputPrefix = versionPrefix + DOWNLOADS_PREFIX;

        for (String key : store.keys(bucket, inputPrefix)) {
            String name = key.substring(inputPrefix.length());
            boolean flatCsv = name.endsWith(".csv") && !name.contains("/");
            if (flatCsv) {
                check(KeyLayout.parseLandingObject(key).isMainCsv(), UNEXPECTED_FULL_INPUT + key);
            }
            if (flatCsv
                    || name.matches("([a-z][a-z0-9_]*)/\\1(?:_[a-z0-9_]+)?\\.csv")
                    || name.matches("([a-z][a-z0-9_]*)/\\1_orderSummary\\.json"))
                continue;

            check(!name.contains("/"), UNEXPECTED_FULL_INPUT + key);

            String featureType;
            String type;
            if (name.endsWith(ORDER_SUMMARY_SUFFIX)) {
                featureType = name.substring(0, name.length() - ORDER_SUMMARY_SUFFIX.length());
                type = ORDER_SUMMARY;
            } else if (name.endsWith(".zip")) {
                featureType = name.substring(0, name.length() - ".zip".length());
                type = ZIP;
            } else {
                throw new IllegalArgumentException(UNEXPECTED_FULL_INPUT + key);
            }

            extractionHeader(featureType);
            check(requiredFiles.contains(key) && found.add(key), UNEXPECTED_FULL_INPUT + key);
            files.add(new InputFile(key, store.version(bucket, key), featureType, type));
        }

        return found.equals(requiredFiles) ? files : null;
    }

    /** Reads and validates the files recorded in the unpack state. */
    public static List<InputFile> fromState(JsonNode state, String versionPrefix) {
        JsonNode entries = state.path(FILES);
        check(entries.isObject() && !entries.isEmpty(), "FULL unpack state has no files");

        var files = new ArrayList<InputFile>();
        for (var field : entries.properties()) {
            files.add(fromStateEntry(field.getKey(), field.getValue(), versionPrefix));
        }

        if (state.path(COMPLETE).asBoolean()) {
            check(
                    files.stream()
                            .allMatch(file -> UNPACKED.equals(entries.path(file.key()).path(STATUS).asText())),
                    "FULL unpack state is marked complete but has pending files");
        }
        return files;
    }

    private static InputFile fromStateEntry(String key, JsonNode entry, String versionPrefix) {
        String versionId = required(entry, VERSION_ID);
        String featureType = required(entry, FEATURE_TYPE);
        String type = required(entry, TYPE);

        String filename =
                switch (type) {
                    case ZIP -> featureType + ".zip";
                    case ORDER_SUMMARY -> featureType + ORDER_SUMMARY_SUFFIX;
                    default -> throw new IllegalArgumentException("Unexpected FULL file type: " + type);
                };

        check(
                !versionId.isBlank() && key.equals(versionPrefix + DOWNLOADS_PREFIX + filename),
                "Invalid FULL file entry");
        extractionHeader(featureType);

        String status = required(entry, STATUS);
        check(PENDING.equals(status) || UNPACKED.equals(status), "Unknown unpacked status");
        check(entry.path(OUTPUT_KEYS).isArray(), "Invalid FULL output keys");
        check(!entry.has(SKIPPED) || entry.path(SKIPPED).isArray(), "Invalid FULL skipped entries");
        check(
                !entry.has(MEMBERS) || (ZIP.equals(type) && entry.path(MEMBERS).isObject()),
                "Invalid FULL member checkpoints");

        if (UNPACKED.equals(status)) {
            check(!entry.path(OUTPUT_KEYS).isEmpty(), "Unpacked file has no output keys");
            if (ZIP.equals(type)) {
                String expected =
                        versionPrefix + DOWNLOADS_PREFIX + featureType + "/" + featureType + ".csv";
                check(
                        entry.path(OUTPUT_KEYS).valueStream()
                                .anyMatch(output -> expected.equals(output.asText())),
                        "FULL primary CSV is not at the import key: " + expected);
            }
        }
        return new InputFile(key, versionId, featureType, type);
    }
}
