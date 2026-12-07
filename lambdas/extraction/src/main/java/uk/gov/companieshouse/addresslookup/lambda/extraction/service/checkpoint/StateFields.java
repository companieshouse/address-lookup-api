package uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint;

/** Field names and status values of the FULL unpack state document. */
public final class StateFields {
    public static final String UNPACKED = "UNPACKED";
    public static final String PENDING = "PENDING";
    public static final String COMPLETE = "complete";
    public static final String ACTION = "action";
    public static final String BYTES = "bytes";
    public static final String OUTPUT_KEY = "outputKey";
    public static final String VERSION_ID = "versionId";
    public static final String PREVIOUS = "previous";
    public static final String SHA256 = "sha256";
    public static final String FEATURE_TYPE = "featureType";
    public static final String TYPE = "type";
    public static final String STATUS = "status";
    public static final String OUTPUT_KEYS = "outputKeys";
    public static final String SKIPPED = "skipped";
    public static final String MEMBERS = "members";
    public static final String FILES = "files";

    private StateFields() {}
}
