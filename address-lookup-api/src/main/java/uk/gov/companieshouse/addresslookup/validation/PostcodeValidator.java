package uk.gov.companieshouse.addresslookup.validation;

import java.util.regex.Pattern;

/** Validates compact UK postcode formats (not whether a postcode exists). */
public final class PostcodeValidator {

    // Compact outward and inward codes, or the special-case postcode GIR0AA.
    private static final Pattern UK_POSTCODE =
            Pattern.compile("^(?:[A-Z]{1,2}\\d[A-Z\\d]?\\d[A-Z]{2}|GIR0AA)$", Pattern.CASE_INSENSITIVE);

    private PostcodeValidator() {}

    /**
     * Checks that the value has a valid compact UK postcode format.
     *
     * @param postcode value to check, may be null
     * @return true when the value is a well-formed postcode with no whitespace
     */
    public static boolean isValid(String postcode) {
        return postcode != null && UK_POSTCODE.matcher(postcode).matches();
    }
}
