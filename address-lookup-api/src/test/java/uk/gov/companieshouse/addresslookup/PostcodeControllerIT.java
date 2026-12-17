package uk.gov.companieshouse.addresslookup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static uk.gov.companieshouse.logging.util.LogContextProperties.REQUEST_ID;

import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import uk.gov.companieshouse.addresslookup.entity.RoyalMailAddressLookup;
import uk.gov.companieshouse.addresslookup.repository.RoyalMailAddressLookupRepository;

/**
 * Integration tests for the /postcode endpoint. Tests the single address lookup without premise,
 * including validation edge cases.
 */
class PostcodeControllerIT extends AddressTestBaseIT {

    @Autowired private RoyalMailAddressLookupRepository repository;

    @Test
    void singleAddressLookupMatchesFirstRowOfFullOrderedLookup() {
        var allRows = repository.findByNormalizedPostcode("WF27QD", false);
        Optional<RoyalMailAddressLookup> firstRow =
                repository.findFirstByNormalizedPostcode("WF27QD", false);

        assertTrue(allRows.size() > 1,
                "fixture postcode must contain multiple rows");
        assertTrue(firstRow.isPresent());
        assertEquals(allRows.get(0).getId(), firstRow.orElseThrow().getId());
    }

    // ========================
    // Happy Path Tests
    // ========================

    @Test
    void shouldReturnAddressGBPostcode() throws Exception {
        this.mockMvc
                .perform(
                        get("/postcode/{postcode}", "WF27QD")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.postcode").value("WF2 7QD"))
                .andExpect(jsonPath("$.premise").doesNotExist())
                .andExpect(jsonPath("$.addressLine1").value("WOODMOOR ROAD"))
                .andExpect(jsonPath("$.postTown").value("WAKEFIELD"))
                .andExpect(jsonPath("$.country").value("GB-ENG"));
    }

    /** Verifies each approved regional fixture through the legacy single-address endpoint. */
    @ParameterizedTest
    @MethodSource("uk.gov.companieshouse.addresslookup.BorderPostcodeFixtures#postcodeCases")
    void shouldReturnAddressForBorderPostcodes(
            String postcode, String expectedPostcode, String expectedCountry) throws Exception {
        this.mockMvc
                .perform(
                        get("/postcode/{postcode}", postcode)
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.postcode").value(expectedPostcode))
                .andExpect(jsonPath("$.country").value(expectedCountry));
    }

    @ParameterizedTest
    @MethodSource("addresses")
    void shouldReturnAddressIslPostcode(
            String postcode,
            String expectedPostcode,
            String expectedAddressLine1,
            String expectedPostTown,
            String expectedCountry)
            throws Exception {
        this.mockMvc
                .perform(
                        get("/postcode/{postcode}", postcode)
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.postcode").value(expectedPostcode))
                .andExpect(jsonPath("$.premise").doesNotExist())
                .andExpect(jsonPath("$.addressLine1").value(expectedAddressLine1))
                .andExpect(jsonPath("$.postTown").value(expectedPostTown))
                .andExpect(jsonPath("$.country").value(expectedCountry));
    }

    // ========================
    // Validation Tests
    // ========================

    @ParameterizedTest
    @ValueSource(
            strings = {
                    "   ",
                    "A",
                    "INVALID",
                    "ZZZZZZ",
                    "INVALID@POSTCODE",
                    "BT557KLEXTRA",
                    "12345",
                    "BT55@7KL",
                    "BT55 7KL",
                    " BT557KL"
            })
    void shouldReturnNotFoundForInvalidPostcodes(String postcode) throws Exception {
        this.mockMvc
                .perform(
                        get("/postcode/{postcode}", postcode)
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist("Content-Type"))
                .andExpect(content().string(""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ZZ1 1ZZ", "AB12 4NY"})
    void shouldReturnNotFoundForUnknownPostcodes(String postcode) throws Exception {
        this.mockMvc
                .perform(
                        get("/postcode/{postcode}", postcode)
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist("Content-Type"))
                .andExpect(content().string(""));
    }

    @Test
    void shouldAcceptLowerCasePostcodeWithoutSpace() throws Exception {
        this.mockMvc
                .perform(
                        get("/postcode/{postcode}", "wf27qd")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.postcode").value("WF2 7QD"));
    }

    /** Legacy has no route for an empty postcode, so Go returns its default plain-text 404. */
    @Test
    void shouldReturnNotFoundForEmptyPostcode() throws Exception {
        this.mockMvc
                .perform(
                        get("/postcode/{postcode}", "")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType("text/plain;charset=UTF-8"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().string("404 page not found\n"));
    }

    @Test
    void shouldReturnNotFoundForTheRemovedQueryParameterRoute() throws Exception {
        this.mockMvc
                .perform(
                        get("/address-lookup-api/postcode")
                                .queryParam("postcode", "WF27QD")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isNotFound());
    }

    // ========================
    // Response Structure Validation Tests
    // ========================

    @Test
    void shouldVerifyPremiseFieldDoesNotExist() throws Exception {
        this.mockMvc
                .perform(
                        get("/postcode/{postcode}", "WF27QD")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.premise").doesNotExist());
    }

    private static Stream<Arguments> addresses() {
        return Stream.of(
                Arguments.of("BT100BU", "BT10 0BU", "PORTER PARK", "BELFAST", "GB-NIR"),
                Arguments.of("BT513TU", "BT51 3TU", "GRANARY CLOSE", "COLERAINE", "GB-NIR"),
                Arguments.of("GY80EE", "GY8 0EE", "LES NOUETTES", "GUERNSEY", "Channel Island"),
                Arguments.of("IM11BD", "IM1 1BD", "PRINCES STREET", "ISLE OF MAN", "Isle of Man"),
                Arguments.of("JE27ND", "JE2 7ND", "LANGLEY PARK", "JERSEY", "Channel Island"));
    }
}
