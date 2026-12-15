package uk.gov.companieshouse.addresslookup;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static uk.gov.companieshouse.logging.util.LogContextProperties.REQUEST_ID;

import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Integration tests for the /multiple-addresses endpoint. Tests the legacy address format with
 * premise information and country mapping.
 */
class MultipleAddressesControllerIT extends AddressTestBaseIT {

    // ========================
    // Happy Path Tests
    // ========================

    @Test
    void shouldReturnMultipleAddressesGBPostcode() throws Exception {
        this.mockMvc
                .perform(
                        get("/multiple-addresses/{postcode}", "AB101AU")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$.length()").value(greaterThan(1)))
                .andExpect(jsonPath("$[0].postcode").value("AB10 1AU"))
                .andExpect(jsonPath("$[0].premise").value("14"))
                .andExpect(jsonPath("$[0].addressLine1").value("NETHERKIRKGATE"))
                .andExpect(jsonPath("$[0].postTown").value("ABERDEEN"))
                .andExpect(jsonPath("$[0].country").value("GB-SCT"))
                .andExpect(jsonPath("$[1].postcode").value("AB10 1AU"))
                .andExpect(jsonPath("$[1].premise").value("FLAT 1"))
                .andExpect(jsonPath("$[1].addressLine1").value("16 NETHERKIRKGATE"))
                .andExpect(jsonPath("$[1].country").value("GB-SCT"));
    }

    /** Verifies each approved regional fixture through the legacy list endpoint. */
    @ParameterizedTest
    @MethodSource("uk.gov.companieshouse.addresslookup.BorderPostcodeFixtures#multipleAddressesCases")
    void shouldReturnMultipleAddressesForBorderPostcodes(
            String postcode, String expectedPostcode, String expectedCountry) throws Exception {
        this.mockMvc
                .perform(
                        get("/multiple-addresses/{postcode}", postcode)
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$.length()").value(greaterThan(0)))
                .andExpect(jsonPath("$[0].postcode").value(expectedPostcode))
                .andExpect(jsonPath("$[0].country").value(expectedCountry));
    }

    /** LL13 7TD has one organisation-only address which in the legacy system
     * would have resulted in no premise, so the list would be empty.
     * This is no longer the case since ALS-158. */
    @Test
    void shouldReturnAddressesWithOnlyAnOrganizationName() throws Exception {
        this.mockMvc
                .perform(
                        get("/multiple-addresses/{postcode}", "LL137TD")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].premise")
                        .value(contains("WREXHAM MAELOR HOSPITAL NHS TRUST")));
    }

    /**
     * Pins the current order: building number as a number, then rows with no number, then
     * building name. Legacy does not sort, so this order is our own and must not change by accident.
     * By udprn alone, 9 would come first.
     */
    @Test
    void shouldReturnAddressesInTheCurrentSortOrder() throws Exception {
        this.mockMvc
                .perform(
                        get("/multiple-addresses/{postcode}", "SY11EB")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$[*].premise")
                                .value(contains("THOMAS GLOVER, 5", "KASHMIR & SILK, 6", "ROYSTON BLYTHE, 9", "10",
                                        "NUMBER 8, 7-8", "7A", "7B")));
    }

    /**
     * ALS-158: Distinguishes organisations with departments at the same building and retains the expected premise
     * and street layouts for other addresses at JE2 3QF.
     */
    @Test
    void shouldDistinguishAdressesBasedOnOrganizationAndDepartment() throws Exception {
        this.mockMvc
                .perform(
                        get("/multiple-addresses/{postcode}", "JE23QF")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$.length()").value(5))
                .andExpect(
                        jsonPath("$[*].premise")
                                .value(contains("CLOTHES SENSE, 14", "CURIOSITY COFFEE, 14", "FLAT 1", "INDEX, 2ND FLOOR",
                                        "THE TASTE")))
                .andExpect(
                        jsonPath("$[*].addressLine1")
                                .value(contains("SAND STREET", "SAND STREET", "20 SAND STREET", "24 SAND STREET",
                                        "SAND STREET")))
                .andExpect(jsonPath("$[?(@.premise == 'CLOTHES SENSE, 14')]").value(hasSize(1)))
                .andExpect(jsonPath("$[?(@.premise == 'CURIOSITY COFFEE, 14')]").value(hasSize(1)))
                .andExpect(jsonPath("$[?(@.premise == 'FLAT 1')]").value(hasSize(1)))
                .andExpect(jsonPath("$[?(@.premise == 'INDEX, 2ND FLOOR')]").value(hasSize(1)))
                .andExpect(jsonPath("$[?(@.premise == 'THE TASTE')]").value(hasSize(1)));
    }

    /**
     * ALS-158: Distinguishes departments of the same organisation at CB3 9DA by including both
     * names in the premise.
     */
    @Test
    void shouldReturnResultWithOrganizationAndDepartment() throws Exception {
        this.mockMvc
                .perform(
                        get("/multiple-addresses/{postcode}", "CB39DA")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(
                        jsonPath("$[*].premise")
                                .value(contains("UNIVERSITY OF CAMBRIDGE, FACULTY OF CLASSICS",
                                        "UNIVERSITY OF CAMBRIDGE, FACULTY OF PHILOSOPHY")))
                .andExpect(
                        jsonPath("$[*].addressLine1")
                                .value(contains("SIDGWICK AVENUE", "SIDGWICK AVENUE")))
                .andExpect(
                        jsonPath("$[?(@.premise == 'UNIVERSITY OF CAMBRIDGE, FACULTY OF CLASSICS')]")
                                .value(hasSize(1)))
                .andExpect(
                        jsonPath("$[?(@.premise == 'UNIVERSITY OF CAMBRIDGE, FACULTY OF PHILOSOPHY')]")
                                .value(hasSize(1)));
    }

    /**
     * ALS-158: Distinguishes addresses with the same building number at DN20 9ED by including the
     * dependent thoroughfare in the first address line when present.
     */
    @Test
    void shouldDistinguishAddressesBasedOnDependantThoroughfare() throws Exception {
        this.mockMvc
                .perform(
                        get("/multiple-addresses/{postcode}", "DN209ED")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(
                        jsonPath("$[*].premise")
                                .value(contains("4", "4")))
                .andExpect(
                        jsonPath("$[*].addressLine1")
                                .value(contains("DUNNS LANE, CHURCH STREET", "CHURCH STREET")))
                .andExpect(
                        jsonPath("$[?(@.premise == '4' && @.addressLine1 == 'DUNNS LANE, CHURCH STREET')]")
                                .value(hasSize(1)))
                .andExpect(
                        jsonPath("$[?(@.premise == '4' && @.addressLine1 == 'CHURCH STREET')]")
                                .value(hasSize(1)));
    }

    @ParameterizedTest
    @MethodSource("addresses")
    void shouldReturnMultipleAddressesIslPostcode(
            String postcode,
            String expectedPostcode,
            String expectedAddressLine1,
            String expectedPostTown,
            String expectedCountry)
            throws Exception {
        this.mockMvc
                .perform(
                        get("/multiple-addresses/{postcode}", postcode)
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$.length()").value(greaterThan(1)))
                .andExpect(jsonPath("$[0].postcode").value(expectedPostcode))
                .andExpect(jsonPath("$[0].addressLine1").value(expectedAddressLine1))
                .andExpect(jsonPath("$[0].postTown").value(expectedPostTown))
                .andExpect(jsonPath("$[0].country").value(expectedCountry));
    }

    /** Legacy postcode lookup layouts reported by testers for each component combination. */
    @ParameterizedTest
    @MethodSource("legacyLayouts")
    void shouldSplitPremiseAndAddressLine1LikeLegacyLookup(
            String postcode, String premise, String addressLine1) throws Exception {
        this.mockMvc
                .perform(
                        get("/multiple-addresses/{postcode}", postcode)
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath(
                                "$[?(@.premise == '"
                                        + premise
                                        + "' && @.addressLine1 == '"
                                        + addressLine1
                                        + "')]")
                                .isNotEmpty());
    }

    // ========================
    // Validation Tests
    // ========================

    @ParameterizedTest
    @ValueSource(
            strings = {
                    "   ",
                    "A",
                    "AB124NYEXTRA",
                    "INVALID",
                    "ZZZZZZ",
                    "INVALID@POSTCODE",
                    "12345",
                    "LU49P1",
                    "' OR '1'='1",
                    "<script>alert(1)"
            })
    void shouldReturnEmptyListForInvalidPostcode(String postcode) throws Exception {
        this.mockMvc
                .perform(
                        get("/multiple-addresses/{postcode}", postcode)
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void shouldReturnNotFoundForTheRemovedQueryParameterRoute() throws Exception {
        this.mockMvc
                .perform(
                        get("/address-lookup-api/multiple-addresses")
                                .queryParam("postcode", "AB101AU")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isNotFound());
    }

    @Test
    void shouldAcceptLowerCasePostcodeWithoutSpace() throws Exception {
        this.mockMvc
                .perform(
                        get("/multiple-addresses/{postcode}", "ab101au")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].postcode").value("AB10 1AU"));
    }

    @ParameterizedTest
    @ValueSource(strings = {" ab101au", "ab10 1au", "AB10 1AU", "ab101au "})
    void shouldReturnEmptyListForPostcodeContainingSpaces(String postcode) throws Exception {
        this.mockMvc
                .perform(
                        get("/multiple-addresses/{postcode}", postcode)
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
    }

    /** Legacy has no route for an empty postcode, so Go returns its default plain-text 404. */
    @Test
    void shouldReturnNotFoundForEmptyPostcode() throws Exception {
        this.mockMvc
                .perform(
                        get("/multiple-addresses/{postcode}", "")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType("text/plain;charset=UTF-8"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().string("404 page not found\n"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ZZ11ZZ", "AB124NY", "CF101PX", "LU4s9PJ"})
    void shouldReturnEmptyArrayForUnknownPostcode(String postcode) throws Exception {
        this.mockMvc
                .perform(
                        get("/multiple-addresses/{postcode}", postcode)
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void shouldVerifyAllAddressesHavePremiseField() throws Exception {
        this.mockMvc
                .perform(
                        get("/multiple-addresses/{postcode}", "AB101AU")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$.length()").value(greaterThan(1)))
                .andExpect(jsonPath("$[0].premise").exists())
                .andExpect(jsonPath("$[1].premise").exists())
                .andExpect(jsonPath("$[2].premise").exists());
    }

    private static Stream<Arguments> legacyLayouts() {
        return Stream.of(
                // sub-building and building name, no number
                Arguments.of("LU49PL", "101 GREEN COURT", "GREEN CLOSE"),
                // building name and number, no sub-building
                Arguments.of("CH11DF", "SIX ONE SIX, UNIT R2", "33 PEPPER STREET"),
                // sub-building and number, no building name
                Arguments.of("CH11DF", "AMNI, UNIT R1", "33 PEPPER STREET"),
                Arguments.of("IM11BD", "FLAT 2", "40 PRINCES STREET"),
                Arguments.of("IM11BD", "FLAT 1", "36 PRINCES STREET"));
    }

    private static Stream<Arguments> addresses() {
        return Stream.of(
                Arguments.of("BT100EQ", "BT10 0EQ", "GARRON CRESCENT", "BELFAST", "GB-NIR"),
                Arguments.of("BT513TU", "BT51 3TU", "GRANARY CLOSE", "COLERAINE", "GB-NIR"),
                Arguments.of("GY79AD", "GY7 9AD", "RUE DES HECHES", "GUERNSEY", "Channel Island"),
                Arguments.of("IM11BD", "IM1 1BD", "2 PRINCES STREET", "ISLE OF MAN", "Isle of Man"),
                Arguments.of("JE27NA", "JE2 7NA", "LES GRANDS VAUX", "JERSEY", "Channel Island"));
    }
}
