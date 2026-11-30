package uk.gov.companieshouse.addresslookup;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import static uk.gov.companieshouse.logging.util.LogContextProperties.REQUEST_ID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/** Verifies setting the server-side policy to false includes classified rows. */
@TestPropertySource(properties = "EXCLUDE_NOT_YET_BUILT=false")
class NotYetBuiltFilteringDisabledControllerIT extends AddressTestBaseIT {

    @Autowired private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void seedClassificationCases() {
        FilteredRoyalMailRows.insertInto(jdbcTemplate);
    }

    @Test
    void includesNotYetBuiltAndPrebuildRowsFromAllEndpointsWhenDisabled() throws Exception {
        mockMvc.perform(
                        get("/address-lookup-api/addresses")
                                .queryParam("postcode", "ZZ999ZZ")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalResults").value(4));

        mockMvc.perform(
                        get("/address-lookup-api/multiple-addresses")
                                .queryParam("postcode", "ZZ999ZZ")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(4));

        mockMvc.perform(
                        get("/address-lookup-api/postcode")
                                .queryParam("postcode", "ZZ999ZZ")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.addressLine1").value("1 TEST ROAD"));
    }
}
