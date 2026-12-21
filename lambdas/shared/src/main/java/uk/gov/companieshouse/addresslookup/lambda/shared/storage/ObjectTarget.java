package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import java.util.Map;

/** Bucket and key of the object being written. */
record ObjectTarget(String bucket, String key) {
    static final String BUCKET_FIELD = "bucket";
    static final String KEY_FIELD = "key";

    Map<String, Object> logFields() {
        return Map.of(BUCKET_FIELD, bucket, KEY_FIELD, key);
    }
}
