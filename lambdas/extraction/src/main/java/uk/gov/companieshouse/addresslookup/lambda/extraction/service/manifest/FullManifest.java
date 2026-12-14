package uk.gov.companieshouse.addresslookup.lambda.extraction.service.manifest;

import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.PREVIOUS;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.VERSION_ID;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.manifest.InputFile.DOWNLOADS_PREFIX;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.manifest.InputFile.ORDER_SUMMARY_SUFFIX;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.required;
import static uk.gov.companieshouse.release.model.DatasetCatalog.extractionHeader;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.ReleaseStore;

/** Reads the FULL data package manifest and derives the download keys it requires. */
public final class FullManifest {
    private static final Set<String> MANIFEST_METADATA =
            Set.of("releaseId", "mode", "target", PREVIOUS, "previousVersionId", "dataPackageId", VERSION_ID);

    private FullManifest() {}

    /** Returns the manifest if present, or null while it has not landed yet. */
    public static JsonNode load(
            ReleaseStore store, String bucket, String versionPrefix, String packageId, String versionId)
            throws IOException {
        JsonNode manifest = store.read(bucket, versionPrefix + "manifest/data_package_manifest.json");
        if (manifest == null)
            return null;
        check(
                "FULL".equals(required(manifest, "mode"))
                        && packageId.equals(required(manifest, "dataPackageId"))
                        && versionId.equals(required(manifest, VERSION_ID))
                        && (!manifest.has(PREVIOUS) || manifest.get(PREVIOUS).isNull()),
                "FULL version manifest does not match request");
        return manifest;
    }

    public static Set<String> requiredDownloadKeys(JsonNode manifest, String versionPrefix) {
        var requiredFiles = new HashSet<String>();
        for (var field : manifest.properties()) {
            String dataset = field.getKey();
            if (MANIFEST_METADATA.contains(dataset))
                continue;
            extractionHeader(dataset);
            JsonNode file = field.getValue();
            check(
                    file.isObject()
                            && file.path("summary").isObject()
                            && file.path("zip").isObject()
                            && (dataset + ".zip").equals(required(file.path("zip"), "fileName")),
                    "Invalid FULL manifest dataset: " + dataset);
            requiredFiles.add(versionPrefix + DOWNLOADS_PREFIX + dataset + ".zip");
            requiredFiles.add(versionPrefix + DOWNLOADS_PREFIX + dataset + ORDER_SUMMARY_SUFFIX);
        }
        check(!requiredFiles.isEmpty(), "FULL manifest has no datasets");
        return requiredFiles;
    }
}
