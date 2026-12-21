package uk.gov.companieshouse.addresslookup.lambda.shared.storage;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** The digests every upload computes: MD5 to verify the supplier checksum, SHA-256 as evidence. */
final class Digests {
    private static final String SHA_256 = "SHA-256";

    private Digests() {}

    static MessageDigest md5() throws NoSuchAlgorithmException {
        // MD5 verifies the supplier checksum; it is not used for security.
        return MessageDigest.getInstance("MD5"); // NOSONAR java:S4790
    }

    static MessageDigest sha256() throws NoSuchAlgorithmException {
        return MessageDigest.getInstance(SHA_256);
    }
}
