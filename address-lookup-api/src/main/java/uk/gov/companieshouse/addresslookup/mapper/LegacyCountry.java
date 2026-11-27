package uk.gov.companieshouse.addresslookup.mapper;

import static java.util.Map.entry;

import java.util.Map;

/**
 * Works out the legacy country from the first two characters of a postcode, as legacy {@code
 * GetCountryFromPostcode} does.
 *
 * <p>The country comes from the request postcode, not from the OS country column. Postcode areas
 * that cross a national border have no single country. The two legacy endpoints show them
 * differently, so each endpoint has its own method.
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
     * Returns the country for /multiple-addresses.
     *
     * @param postcode upper-cased request postcode
     * @return the country, or an empty string for a border area
     */
    public static String forMultipleAddresses(String postcode) {
        String country = fromPostcode(postcode);
        return BORDER_AREA.equals(country) ? "" : country;
    }

    /**
     * Returns the country for /postcode.
     *
     * @param postcode upper-cased request postcode
     * @return the country, or null for a border area
     */
    public static String forPostcode(String postcode) {
        String country = fromPostcode(postcode);
        return BORDER_AREA.equals(country) ? null : country;
    }

    private static String fromPostcode(String postcode) {
        if (postcode.length() < POSTCODE_PREFIX_LENGTH) {
            return ENGLAND;
        }
        String postcodePrefix = postcode.substring(0, POSTCODE_PREFIX_LENGTH);
        return COUNTRY_BY_POSTCODE_PREFIX.getOrDefault(postcodePrefix, ENGLAND);
    }
}

