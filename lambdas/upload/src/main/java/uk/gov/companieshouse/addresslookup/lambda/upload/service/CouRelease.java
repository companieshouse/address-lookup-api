package uk.gov.companieshouse.addresslookup.lambda.upload.service;

import java.time.Instant;
import java.util.Map;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.release.model.Dataset;

/**
 * One Landing version directory under the COU feed, with its manifest and the pinned S3 versions of
 * its main CSVs. A release that is not ready (unpack incomplete, scan pending or tagged) carries no
 * pinned versions and says why, so the selector can wait instead of skipping ahead. Its manifest is
 * null when it could not be read yet, or when it was read but is invalid ({@code rejected}).
 * {@code landedAt} is the oldest S3 LastModified in the directory, or null when unknown. It dates the
 * download; the newest would date Extraction, which rewrites the unpack state later.
 */
public record CouRelease(
        KeyLayout.PackageVersion version,
        UploadManifest manifest,
        boolean ready,
        boolean rejected,
        String notReadyDetail,
        Map<Dataset, String> csvVersions,
        Instant landedAt) {

    /** @param manifest null when the manifest is not readable yet */
    public static CouRelease notReady(
            KeyLayout.PackageVersion version, UploadManifest manifest, String detail) {
        return new CouRelease(version, manifest, false, false, detail, Map.of(), null);
    }

    /** A version whose manifest exists and is certified but cannot be used as a COU manifest. */
    public static CouRelease rejected(KeyLayout.PackageVersion version, String detail) {
        return new CouRelease(version, null, false, true, detail, Map.of(), null);
    }

    public static CouRelease ready(
            KeyLayout.PackageVersion version,
            UploadManifest manifest,
            Map<Dataset, String> csvVersions) {
        return new CouRelease(version, manifest, true, false, null, Map.copyOf(csvVersions), null);
    }

    /** This release with the directory's oldest S3 LastModified time. */
    public CouRelease withLandedAt(Instant time) {
        return new CouRelease(version, manifest, ready, rejected, notReadyDetail, csvVersions, time);
    }

    public boolean hasManifest() {
        return manifest != null;
    }

    public String releaseId() {
        return manifest.releaseId().toString();
    }
}
