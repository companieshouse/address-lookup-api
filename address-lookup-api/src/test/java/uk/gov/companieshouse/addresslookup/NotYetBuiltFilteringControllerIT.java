package uk.gov.companieshouse.addresslookup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import static uk.gov.companieshouse.logging.util.LogContextProperties.REQUEST_ID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** Verifies the default server-side policy across all public lookup routes. */
class NotYetBuiltFilteringControllerIT extends AddressTestBaseIT {

    @Autowired private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void seedClassificationCases() {
        FilteredRoyalMailRows.insertInto(jdbcTemplate);
    }

    @Test
    void excludesNotYetBuiltButKeepsBothPafRowsByDefault() throws Exception {
        assertEquals(
                3,
                jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM os_data.add_gb_royalmailaddress_v2 WHERE postcode = ?",
                        Integer.class,
                        FilteredRoyalMailRows.POSTCODE));

        mockMvc.perform(
                        get("/address-lookup-api/addresses")
                                .queryParam("postcode", "ZZ999ZZ")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalResults").value(2))
                .andExpect(jsonPath("$.addresses[0].buildingName").value("2 BUILT"))
                .andExpect(jsonPath("$.addresses[1].buildingName").value("4 PREBUILD"));

        mockMvc.perform(
                        get("/address-lookup-api/multiple-addresses")
                                .queryParam("postcode", "ZZ999ZZ")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].premise").value("2 BUILT"))
                .andExpect(jsonPath("$[1].premise").value("4 PREBUILD"));

        mockMvc.perform(
                        get("/address-lookup-api/postcode")
                                .queryParam("postcode", "ZZ999ZZ")
                                .header(REQUEST_ID.value(), "request_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.addressLine1").value("BUILT ROAD"));
    }
}
