package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import software.amazon.awssdk.services.s3.model.S3Exception;

/** Writes at the same key unconditionally; an unexpected conditional conflict still fails. */
final class OverwriteExisting implements ExistingObjectPolicy {

    @Override
    public boolean overwritesExisting() {
        return true;
    }

    @Override
    public String resolveObjectConflict(
            ObjectTarget target, String uploadId, String sha256, S3Exception conflict) {
        throw conflict;
    }

    @Override
    public void resolveEvidenceConflict(
            ObjectTarget target, String checksumKey, String evidence, S3Exception conflict) {
        throw conflict;
    }
}
