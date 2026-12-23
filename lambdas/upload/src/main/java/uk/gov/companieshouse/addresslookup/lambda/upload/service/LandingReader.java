package uk.gov.companieshouse.addresslookup.lambda.upload.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.ReleaseStore;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.addresslookup.lambda.upload.config.UploadProperties;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;
import uk.gov.companieshouse.release.model.Dataset;

/**
 * Reads the COU feed under {@code landing/daily_cou/<package>/} only. Every object is resolved to
 * its current version with HEAD, checked for the GuardDuty {@code NO_THREATS_FOUND} tag and then
 * read pinned to that version, so a version that changes mid-run cannot be mixed. Sub-table CSVs
 * are never opened.
 */
public final class LandingReader {
    private static final Logger LOG = LoggerFactory.getLogger(LandingReader.class.getName());
    private static final String COMPLETE = "complete";

    private final ReleaseStore store;
    private final String bucket;
    private final String packageId;

    public LandingReader(S3Client s3, UploadProperties properties) {
        this.store = new ReleaseStore(s3);
        this.bucket = properties.landingBucket();
        this.packageId = properties.packageId();
    }

    /**
     * Lists the COU prefix and inspects every version directory found under it. The CSVs of a release
     * at or before the last applied target are not checked, so the cost of a run does not grow with
     * six CSV checks for every release ever landed.
     *
     * @param lastAppliedTarget the target at the tail of release_history
     * @return one candidate per version directory, ready or not; an invalid manifest is a rejected
     *  candidate rather than an exception, so one bad directory cannot hide the others
     * @throws S3Exception on any S3 failure other than a missing object
     */
    public List<CouRelease> discover(LocalDate lastAppliedTarget) {
        String prefix = KeyLayout.feedManifestPrefix(KeyLayout.Feed.DAILY_COU) + packageId + "/";
        // Each version directory with the oldest LastModified of its objects (null when none has one).
        var versions = new TreeMap<String, Instant>();
        for (var listed : store.keysWithLastModified(bucket, prefix).entrySet()) {
            String key = listed.getKey();
            // The listing is prefix-scoped; anything else means the request or fake is wrong.
            if (!key.startsWith(prefix))
                throw new IllegalStateException("Listed key outside the COU prefix: " + key);
            String remainder = key.substring(prefix.length());
            int slash = remainder.indexOf('/');
            if (slash <= 0)
                continue;
            String versionId = remainder.substring(0, slash);
            if (!KeyLayout.isValidComponent(versionId))
                throw new IllegalStateException("Invalid version directory: " + versionId);
            Instant time = listed.getValue();
            if (time == null)
                versions.putIfAbsent(versionId, null);
            else
                versions.merge(versionId, time, LandingReader::older);
        }
        var releases = new ArrayList<CouRelease>();
        versions.forEach(
                (versionId, landedAt) -> releases.add(
                        inspect(newPackageVersion(versionId), lastAppliedTarget).withLandedAt(landedAt)));
        return releases;
    }

    private static Instant older(Instant first, Instant second) {
        return second.isBefore(first) ? second : first;
    }

    /**
     * Opens one dataset's main CSV, pinned to the version discovered for the release.
     *
     * @param release a ready release, so its CSV versions are pinned
     */
    public InputStream openMainCsv(CouRelease release, Dataset dataset) {
        String key =
                KeyLayout.extractedCsvKey(release.version(), dataset, dataset.datasetName() + ".csv");
        return store.open(bucket, key, release.csvVersions().get(dataset));
    }

    private CouRelease inspect(KeyLayout.PackageVersion version, LocalDate lastAppliedTarget) {
        String unpackKey = KeyLayout.unpackStateKey(version);
        String unpackVersion = versionOrNull(bucket, unpackKey);
        if (unpackVersion == null)
            return CouRelease.notReady(version, null, "unpack state missing");
        if (!clean(unpackKey, unpackVersion))
            return CouRelease.notReady(version, null, "unpack state not certified");
        JsonNode state;
        try {
            state = readJsonOrNull(unpackKey, unpackVersion);
        } catch (IllegalArgumentException _) {
            return CouRelease.notReady(version, null, "unpack state unreadable");
        }
        if (state == null || !state.path(COMPLETE).asBoolean(false))
            return CouRelease.notReady(version, null, "unpack incomplete");

        String manifestKey = KeyLayout.dataPackageManifestKey(version);
        String manifestVersion = versionOrNull(bucket, manifestKey);
        if (manifestVersion == null)
            return CouRelease.notReady(version, null, "manifest missing");
        if (!clean(manifestKey, manifestVersion))
            return CouRelease.notReady(version, null, "manifest not certified");

        UploadManifest manifest;
        try {
            JsonNode manifestJson = readJsonOrNull(manifestKey, manifestVersion);
            if (manifestJson == null)
                return CouRelease.notReady(version, null, "manifest unreadable");
            manifest = UploadManifest.read(manifestJson, packageId);
        } catch (IllegalArgumentException | DateTimeException e) {
            return CouRelease.rejected(version, "manifest: " + e.getMessage());
        }

        // Still a candidate: the selector needs the last applied release to date the others.
        if (!manifest.target().isAfter(lastAppliedTarget))
            return CouRelease.notReady(version, manifest, "at or before the last applied target");

        var csvVersions = new LinkedHashMap<Dataset, String>();
        for (Dataset dataset : Dataset.values()) {
            String csvKey =
                    KeyLayout.extractedCsvKey(version, dataset, dataset.datasetName() + ".csv");
            String csvVersion = versionOrNull(bucket, csvKey);
            if (csvVersion == null)
                return CouRelease.notReady(version, manifest, "CSV missing: " + dataset.datasetName());
            if (!clean(csvKey, csvVersion))
                return CouRelease.notReady(
                        version, manifest, "CSV not certified: " + dataset.datasetName());
            csvVersions.put(dataset, csvVersion);
        }
        return CouRelease.ready(version, manifest, csvVersions);
    }

    /** False when the scan is pending or has found threats; a threat is logged for the operator. */
    private boolean clean(String key, String version) {
        try {
            return store.isClean(bucket, key, version);
        } catch (IllegalStateException e) {
            LOG.error("GuardDuty scan not clean", e, Map.of("key", key, "version", version));
            return false;
        }
    }

    /** The current version of an object, or null when it does not exist; other S3 failures propagate. */
    private String versionOrNull(String bucket, String key) {
        try {
            return store.version(bucket, key);
        } catch (S3Exception e) {
            if (e.statusCode() == 404)
                return null;
            throw e;
        }
    }

    /**
     * The object parsed as JSON, or null when it does not exist.
     *
     * @throws IllegalArgumentException when the object is not valid JSON
     * @throws IllegalStateException when it cannot be read; other S3 failures propagate
     */
    private JsonNode readJsonOrNull(String key, String version) {
        try {
            return store.read(bucket, key, version);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("not valid JSON", e);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read s3://" + bucket + "/" + key, e);
        } catch (S3Exception e) {
            if (e.statusCode() == 404)
                return null;
            throw e;
        }
    }

    private KeyLayout.PackageVersion newPackageVersion(String versionId) {
        return new KeyLayout.PackageVersion(KeyLayout.Feed.DAILY_COU, packageId, versionId);
    }
}
