package uk.gov.companieshouse.addresslookup.mapper;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class LegacyCountryTest {

    /**
     * Every prefix from legacy helpers/postcode.go, plus prefixes that fall back to England. An
     * empty value is null. A quoted empty value ('') is an empty string.
     */
    @ParameterizedTest
    @CsvSource({
            // postcode, /multiple-addresses country, /postcode country
            "AB101AU, GB-SCT, GB-SCT",
            "DD11AA, GB-SCT, GB-SCT",
            "EH11AA, GB-SCT, GB-SCT",
            "FK11AA, GB-SCT, GB-SCT",
            "G11AA, GB-SCT, GB-SCT",
            "G21AA, GB-SCT, GB-SCT",
            "G31AA, GB-SCT, GB-SCT",
            "G41AA, GB-SCT, GB-SCT",
            "G51AA, GB-SCT, GB-SCT",
            "G61AA, GB-SCT, GB-SCT",
            "G71AA, GB-SCT, GB-SCT",
            "G81AA, GB-SCT, GB-SCT",
            "G91AA, GB-SCT, GB-SCT",
            "HS85JT, GB-SCT, GB-SCT",
            "IV11AA, GB-SCT, GB-SCT",
            "KA11AA, GB-SCT, GB-SCT",
            "KW11AA, GB-SCT, GB-SCT",
            "KY11AA, GB-SCT, GB-SCT",
            "ML11AA, GB-SCT, GB-SCT",
            "PA11AA, GB-SCT, GB-SCT",
            "PH11AA, GB-SCT, GB-SCT",
            "ZE11AA, GB-SCT, GB-SCT",
            "LL137TD, GB-WLS, GB-WLS",
            "NP253EQ, GB-WLS, GB-WLS",
            "LD11AA, GB-WLS, GB-WLS",
            "CF101AA, GB-WLS, GB-WLS",
            "SA11AA, GB-WLS, GB-WLS",
            "BT100EQ, GB-NIR, GB-NIR",
            "GY79AD, Channel Island, Channel Island",
            "JE27NA, Channel Island, Channel Island",
            "IM11BD, Isle of Man, Isle of Man",
            "DG89JA, '', ",
            "NE119NU, '', ",
            "CA11AA, '', ",
            "TD12SJ, '', ",
            "CH11DF, '', ",
            "SY217BL, '', ",
            "HR11AD, '', ",
            "WF27QD, GB-ENG, GB-ENG",
            "GL517EG, GB-ENG, GB-ENG",
            "B790JR, GB-ENG, GB-ENG",
            "A, GB-ENG, GB-ENG"
    })
    void countryFallsBackToThePostcodePrefix(
            String postcode, String multipleAddressesCountry, String postcodeCountry) {
        assertAll(
                () -> assertEquals(
                        multipleAddressesCountry,
                        LegacyCountry.forMultipleAddresses(postcode)),
                () -> assertEquals(postcodeCountry, LegacyCountry.forPostcode(postcode)));
    }

    @ParameterizedTest
    @CsvSource({
            // OS country, postcode, /multiple-addresses country, /postcode country
            "England, DG89JA, GB-ENG, GB-ENG",
            "Scotland, NE119NU, GB-SCT, GB-SCT",
            "Wales, SW1A1AA, GB-WLS, GB-WLS",
            "'Northern Ireland', EH93FG, GB-NIR, GB-NIR",
            "England, NP167EB, GB-ENG, GB-ENG",
            "'Channel Island', DG89JA, 'Channel Island', 'Channel Island'",
            "'Channel Islands', DG89JA, 'Channel Island', 'Channel Island'",
            "Jersey, DG89JA, 'Channel Island', 'Channel Island'",
            "Guernsey, DG89JA, 'Channel Island', 'Channel Island'",
            "'Isle of Man', DG89JA, 'Isle of Man', 'Isle of Man'"
    })
    void osCountryTakesPrecedenceOverPostcodePrefix(
            String osCountry,
            String postcode,
            String multipleAddressesCountry,
            String postcodeCountry) {
        assertAll(
                () -> assertEquals(
                        multipleAddressesCountry,
                        LegacyCountry.forMultipleAddresses(osCountry, postcode)),
                () -> assertEquals(
                        postcodeCountry, LegacyCountry.forPostcode(osCountry, postcode)));
    }

    @ParameterizedTest
    @NullSource
    @EmptySource
    @ValueSource(strings = {"   ", "unmapped"})
    void missingOrUnmappedOsCountryFallsBackToPostcodePrefix(String osCountry) {
        assertAll(
                () -> assertEquals(
                        "GB-SCT", LegacyCountry.forMultipleAddresses(osCountry, "EH93FG")),
                () -> assertEquals(
                        "GB-SCT", LegacyCountry.forPostcode(osCountry, "EH93FG")),
                () -> assertEquals(
                        "", LegacyCountry.forMultipleAddresses(osCountry, "DG165DN")),
                () -> assertNull(LegacyCountry.forPostcode(osCountry, "DG165DN")));
    }
}
