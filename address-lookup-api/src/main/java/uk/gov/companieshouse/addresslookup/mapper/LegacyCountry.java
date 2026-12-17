package uk.gov.companieshouse.addresslookup.mapper;

import static java.util.Map.entry;

import java.util.Locale;
import java.util.Map;

/**
 * Maps OS address countries to the legacy wire format, falling back to the postcode prefix as
 * legacy {@code GetCountryFromPostcode} does.
 *
 * <p>Postcode areas that cross a national border have no single country when the OS country is
 * unavailable. The two legacy endpoints show that unresolved value differently, so each endpoint
 * has its own method.
 */
public final class LegacyCountry {

    private static final String ENGLAND = "GB-ENG";
    private static final String SCOTLAND = "GB-SCT";
    private static final String WALES = "GB-WLS";
    private static final String NORTHERN_IRELAND = "GB-NIR";
    private static final String CHANNEL_ISLAND = "Channel Island";
    private static final String ISLE_OF_MAN = "Isle of Man";
    private static final String BORDER_AREA = "border";

    private static final int POSTCODE_PREFIX_LENGTH = 2;

    private static final Map<String, String> COUNTRY_BY_OS_COUNTRY =
            Map.ofEntries(
                    entry("england", ENGLAND),
                    entry("scotland", SCOTLAND),
                    entry("wales", WALES),
                    entry("northern ireland", NORTHERN_IRELAND),
                    entry("channel island", CHANNEL_ISLAND),
                    entry("channel islands", CHANNEL_ISLAND),
                    entry("jersey", CHANNEL_ISLAND),
                    entry("guernsey", CHANNEL_ISLAND),
                    entry("isle of man", ISLE_OF_MAN));

    private static final Map<String, String> COUNTRY_BY_POSTCODE_PREFIX =
            Map.ofEntries(
                    entry("AB", SCOTLAND),
                    entry("DD", SCOTLAND),
                    entry("EH", SCOTLAND),
                    entry("FK", SCOTLAND),
                    entry("G1", SCOTLAND),
                    entry("G2", SCOTLAND),
                    entry("G3", SCOTLAND),
                    entry("G4", SCOTLAND),
                    entry("G5", SCOTLAND),
                    entry("G6", SCOTLAND),
                    entry("G7", SCOTLAND),
                    entry("G8", SCOTLAND),
                    entry("G9", SCOTLAND),
                    entry("HS", SCOTLAND),
                    entry("IV", SCOTLAND),
                    entry("KA", SCOTLAND),
                    entry("KW", SCOTLAND),
                    entry("KY", SCOTLAND),
                    entry("ML", SCOTLAND),
                    entry("PA", SCOTLAND),
                    entry("PH", SCOTLAND),
                    entry("ZE", SCOTLAND),
                    entry("DG", BORDER_AREA),
                    entry("NE", BORDER_AREA),
                    entry("CA", BORDER_AREA),
                    entry("TD", BORDER_AREA),
                    entry("CH", BORDER_AREA),
                    entry("SY", BORDER_AREA),
                    entry("HR", BORDER_AREA),
                    entry("LL", WALES),
                    entry("NP", WALES),
                    entry("LD", WALES),
                    entry("CF", WALES),
                    entry("SA", WALES),
                    entry("GY", CHANNEL_ISLAND),
                    entry("JE", CHANNEL_ISLAND),
                    entry("BT", NORTHERN_IRELAND),
                    entry("IM", ISLE_OF_MAN));

    private LegacyCountry() {}

    /**
     * Returns the postcode-prefix fallback for /multiple-addresses.
     *
     * @param postcode upper-cased request postcode
     * @return the country, or an empty string for a border area
     */
    public static String forMultipleAddresses(String postcode) {
        return forMultipleAddresses(null, postcode);
    }

    /**
     * Returns the OS country when recognised, otherwise the postcode-prefix fallback for
     * /multiple-addresses.
     *
     * @param osCountry country from the OS address record
     * @param postcode upper-cased request postcode
     * @return the country, or an empty string when neither source resolves it
     */
    public static String forMultipleAddresses(String osCountry, String postcode) {
        String country = fromAddressOrPostcode(osCountry, postcode);
        return BORDER_AREA.equals(country) ? "" : country;
    }

    /**
     * Returns the postcode-prefix fallback for /postcode.
     *
     * @param postcode upper-cased request postcode
     * @return the country, or null for a border area
     */
    public static String forPostcode(String postcode) {
        return forPostcode(null, postcode);
    }

    /**
     * Returns the OS country when recognised, otherwise the postcode-prefix fallback for
     * /postcode.
     *
     * @param osCountry country from the OS address record
     * @param postcode upper-cased request postcode
     * @return the country, or null when neither source resolves it
     */
    public static String forPostcode(String osCountry, String postcode) {
        String country = fromAddressOrPostcode(osCountry, postcode);
        return BORDER_AREA.equals(country) ? null : country;
    }

    private static String fromAddressOrPostcode(String osCountry, String postcode) {
        if (osCountry != null) {
            String country = COUNTRY_BY_OS_COUNTRY.get(osCountry.trim().toLowerCase(Locale.ROOT));
            if (country != null) {
                return country;
            }
        }
        return fromPostcode(postcode);
    }

    private static String fromPostcode(String postcode) {
        if (postcode.length() < POSTCODE_PREFIX_LENGTH) {
            return ENGLAND;
        }
        String postcodePrefix = postcode.substring(0, POSTCODE_PREFIX_LENGTH);
        return COUNTRY_BY_POSTCODE_PREFIX.getOrDefault(postcodePrefix, ENGLAND);
    }
}
