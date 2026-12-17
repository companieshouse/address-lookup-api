package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import java.util.List;
import java.util.Optional;

/** Reads what aws_s3 cannot: the object keys and the GuardDuty scan tags in Landing. */
interface LandingSource {
    /** Tag key GuardDuty Malware Protection writes on every scanned Landing object. */
    String SCAN_STATUS_TAG = "GuardDutyMalwareScanStatus";

    String CLEAN = "NO_THREATS_FOUND";

    List<String> listKeys(String bucket, String prefix);

    /** The scan tag value, or empty while the object is untagged (the scan is still running). */
    Optional<String> scanStatus(String bucket, String key);
}
