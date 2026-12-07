package uk.gov.companieshouse.addresslookup;

import static org.hamcrest.Matchers.greaterThan;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
 * Integration tests for the /addresses endpoint. Tests the full address lookup response with total
 * results and address list.
 */
class AddressesControllerIT extends AddressTestBaseIT {

    // ========================
    // Happy Path Tests
    // ========================

    @Test
    void shouldReturnAddressesGBPostcode() throws Exception {
        this.mockMvc
                .perform(
                        get("/address-lookup-api/addresses")
                                .queryParam("postcode", "WF27QD")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalResults").value(34))
                .andExpect(jsonPath("$.addresses[0].udprn").value(26394058))
                .andExpect(jsonPath("$.addresses[0].postcode").value("WF2 7QD"));
    }

    @ParameterizedTest
    @MethodSource("addresses")
    void shouldReturnAddressesIslPostcode(
            String postcode, String expectedPostcode, String expectedPostTown) throws Exception {
        this.mockMvc
                .perform(
                        get("/address-lookup-api/addresses")
                                .queryParam("postcode", postcode)
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalResults").value(greaterThan(1)))
                .andExpect(jsonPath("$.addresses[0].postcode").value(expectedPostcode))
                .andExpect(jsonPath("$.addresses[0].postTown").value(expectedPostTown));
    }

    // ========================
    // Validation Tests
    // ========================

    @ParameterizedTest
    @ValueSource(strings = {"INVALID", "ALONGPOSTCODE", "12345", "WF27QDX"})
    void shouldReturnBadRequestForInvalidPostcode(String postcode) throws Exception {
        this.mockMvc
                .perform(
                        get("/address-lookup-api/addresses")
                                .queryParam("postcode", postcode)
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isBadRequest());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                    " WF27QD",
                    "WF2 7QD",
                    "wf2 7qd",
                    "WF27QD ",
                    "   ",
                    "WF27QD!",
                    "INVALID@POSTCODE"
            })
    void shouldReturnNotFoundForPostcodeContainingSpacesOrSpecialCharacters(String postcode)
            throws Exception {
        this.mockMvc
                .perform(
                        get("/address-lookup-api/addresses")
                                .queryParam("postcode", postcode)
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isNotFound());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ZZ11ZZ", "CF101PX"})
    void shouldReturnEmptyResultsForUnknownPostcode(String postcode) throws Exception {
        this.mockMvc
                .perform(
                        get("/address-lookup-api/addresses")
                                .queryParam("postcode", postcode)
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalResults").value(0))
                .andExpect(jsonPath("$.addresses").isArray())
                .andExpect(jsonPath("$.addresses").isEmpty());
    }

    private static Stream<Arguments> addresses() {
        return Stream.of(
                Arguments.of("BT100EQ", "BT10 0EQ", "BELFAST"),
                Arguments.of("BT513TU", "BT51 3TU", "COLERAINE"),
                Arguments.of("GY79AD", "GY7 9AD", "GUERNSEY"),
                Arguments.of("IM11BD", "IM1 1BD", "ISLE OF MAN"),
                Arguments.of("JE27NA", "JE2 7NA", "JERSEY"));
    }
}
