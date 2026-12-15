package uk.gov.companieshouse.addresslookup.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.ServletException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mapstruct.factory.Mappers;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import uk.gov.companieshouse.addresslookup.entity.RoyalMailAddressLookup;
import uk.gov.companieshouse.addresslookup.mapper.LegacyAddressMapper;
import uk.gov.companieshouse.addresslookup.mapper.RoyalMailAddressMapper;
import uk.gov.companieshouse.addresslookup.model.LegacyAddress;
import uk.gov.companieshouse.addresslookup.model.RoyalMailAddressDto;
import uk.gov.companieshouse.addresslookup.repository.RoyalMailAddressLookupRepository;
import uk.gov.companieshouse.addresslookup.service.AddressLookupService;

@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class AddressLookupControllerTest {

    private static final boolean EXCLUDE_NOT_YET_BUILT = false;

    private static final String DATABASE_ERROR_MESSAGE =
            "Error querying the database for the given postcode";
    private static final String ERROR_EVENT = "\"event\":\"error\"";

    @Mock private AddressLookupService addressLookupService;

    @InjectMocks private AddressLookupController controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc =
                MockMvcBuilders.standaloneSetup(controller)
                        .setControllerAdvice(new LegacyLookupExceptionHandler())
                        .build();
    }

    @Test
    void multipleAddresses_shouldReturnAddressesForPostcode() throws Exception {
        when(addressLookupService.lookupLegacyAddressesByPostcode("SW1A1AA"))
                .thenReturn(
                        List.of(
                                new LegacyAddress(
                                        "SW1A 1AA",
                                        "10 Downing Street",
                                        "Whitehall",
                                        null,
                                        "London",
                                        "GB-ENG")));

        mockMvc.perform(get("/multiple-addresses/{postcode}", "SW1A1AA"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].postcode").value("SW1A 1AA"));
    }

    @Test
    void addresses_shouldReturnNotFoundForEmptyPostcode() throws Exception {
        mockMvc.perform(get("/address-lookup-api/addresses").queryParam("postcode", ""))
                .andExpect(status().isNotFound());
        verifyNoInteractions(addressLookupService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/multiple-addresses/", "/postcode/"})
    void legacyPathWithEmptyPostcodeReturnsTheGoDefaultNotFound(String path) throws Exception {
        mockMvc.perform(get(path))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType("text/plain;charset=UTF-8"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().string("404 page not found\n"));
        verifyNoInteractions(addressLookupService);
    }

    @Test
    void addresses_shouldReturnStructuredResponseForPostcode() throws Exception {
        when(addressLookupService.lookupByPostcode("SW1A1AA"))
                .thenReturn(
                        List.of(
                                new RoyalMailAddressDto(
                                        123,
                                        456L,
                                        "Company",
                                        "Department",
                                        "Flat 1",
                                        "Building",
                                        16,
                                        "Old Road",
                                        "Main Road",
                                        "Village",
                                        "District",
                                        "London",
                                        "SW1A 1AA",
                                        "1A",
                                        new BigDecimal("51.5000"),
                                        new BigDecimal("-0.1000"))));

        mockMvc.perform(get("/address-lookup-api/addresses").queryParam("postcode", "SW1A1AA"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.postcode").value("SW1A1AA"))
                .andExpect(jsonPath("$.totalResults").value(1))
                .andExpect(jsonPath("$.addresses[0].udprn").value(123))
                .andExpect(jsonPath("$.addresses[0].latitude").value(51.5));
    }

    @Test
    void postcode_shouldReturnLegacyAddressWhenFound() throws Exception {
        when(addressLookupService.lookupLegacyAddressByPostcode("SW1A1AA"))
                .thenReturn(
                        Optional.of(
                                new LegacyAddress(
                                        "SW1A 1AA",
                                        "10",
                                        "Downing Street",
                                        null,
                                        "London",
                                        "GB-ENG")));

        mockMvc.perform(get("/postcode/{postcode}", "SW1A1AA"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.premise").value("10"))
                .andExpect(jsonPath("$.country").value("GB-ENG"));
    }

    @Test
    void postcode_shouldReturnTheFirstAddressInRepositoryOrder() throws Exception {
        RoyalMailAddressLookup firstAddress = addressWithLocality("FIRST ROW");
        RoyalMailAddressLookup secondAddress = addressWithLocality("SECOND ROW");
        RoyalMailAddressLookupRepository repository = mock(RoyalMailAddressLookupRepository.class);
        when(repository.findFirstByNormalizedPostcode("SY11EB", EXCLUDE_NOT_YET_BUILT))
                .thenReturn(Optional.of(firstAddress));
        AddressLookupService realService =
                new AddressLookupService(
                        repository,
                        Mappers.getMapper(LegacyAddressMapper.class),
                        Mappers.getMapper(RoyalMailAddressMapper.class), EXCLUDE_NOT_YET_BUILT);
        MockMvc mockMvcWithRealService =
                MockMvcBuilders.standaloneSetup(new AddressLookupController(realService))
                        .setControllerAdvice(new LegacyLookupExceptionHandler())
                        .build();

        mockMvcWithRealService
                .perform(get("/postcode/{postcode}", "SY11EB"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.postcode").value("SY1 1EB"))
                .andExpect(jsonPath("$.premise").doesNotExist())
                .andExpect(jsonPath("$.addressLine1").value("ST. MARYS STREET"))
                .andExpect(jsonPath("$.addressLine2").value("FIRST ROW"))
                .andExpect(jsonPath("$.postTown").value("SHREWSBURY"));
    }

    @Test
    void postcode_shouldReturnNotFoundWhenNoAddressIsFound() throws Exception {
        when(addressLookupService.lookupLegacyAddressByPostcode("ZZ11ZZ"))
                .thenReturn(Optional.empty());

        mockMvc.perform(get("/postcode/{postcode}", "ZZ11ZZ"))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist("Content-Type"))
                .andExpect(content().string(""));
    }

    /** /addresses errors still go to Spring's own error handling, with the reason kept. */
    @ParameterizedTest
    @ValueSource(strings = {"sw1a1aa", "GIR0AA"})
    void addresses_acceptsCompactPostcodesInAnyCase(String postcode) throws Exception {
        when(addressLookupService.lookupByPostcode(postcode)).thenReturn(List.of());

        mockMvc.perform(get("/address-lookup-api/addresses").queryParam("postcode", postcode))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.postcode").value(postcode))
                .andExpect(jsonPath("$.totalResults").value(0));

        org.mockito.Mockito.verify(addressLookupService).lookupByPostcode(postcode);
    }

    @ParameterizedTest
    @ValueSource(strings = {"sw1a1aa", "GIR0AA"})
    void multipleAddresses_acceptsCompactPostcodesInAnyCase(String postcode) throws Exception {
        when(addressLookupService.lookupLegacyAddressesByPostcode(postcode)).thenReturn(List.of());

        mockMvc.perform(get("/multiple-addresses/{postcode}", postcode))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());

        org.mockito.Mockito.verify(addressLookupService).lookupLegacyAddressesByPostcode(postcode);
    }

    @ParameterizedTest
    @ValueSource(strings = {"sw1a1aa", "GIR0AA"})
    void postcode_acceptsCompactPostcodesInAnyCase(String postcode) throws Exception {
        String expectedPostcode = postcode.equalsIgnoreCase("GIR0AA") ? "GIR 0AA" : "SW1A 1AA";
        LegacyAddress expected =
                new LegacyAddress(expectedPostcode, null, "STREET", "", "TOWN", "");
        when(addressLookupService.lookupLegacyAddressByPostcode(postcode))
                .thenReturn(Optional.of(expected));

        mockMvc.perform(get("/postcode/{postcode}", postcode))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.postcode").value(expectedPostcode));

        org.mockito.Mockito.verify(addressLookupService).lookupLegacyAddressByPostcode(postcode);
    }

    @ParameterizedTest
    @ValueSource(strings = {"12345", "SW1A1AAX"})
    void addresses_shouldReturnBadRequestForInvalidPostcode(String postcode) throws Exception {
        mockMvc.perform(get("/address-lookup-api/addresses").queryParam("postcode", postcode))
                .andExpect(status().isBadRequest())
                .andExpect(status().reason("Invalid postcode"));
        verifyNoInteractions(addressLookupService);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                    "12345", "SW1A@1AA", " SW1A1AA", "SW1A 1AA", "SW1A1AAX",
                    "\tSW1A1AA", "SW1A-1AA"})
    void postcode_shouldReturnNotFoundForInvalidPostcode(String postcode) throws Exception {
        mockMvc.perform(get("/postcode/{postcode}", postcode))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist("Content-Type"))
                .andExpect(content().string(""));
        verifyNoInteractions(addressLookupService);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                    " SW1A1AA", "SW1A 1AA", "SW1A1AA ", "SW1A1AA!", "SW1A@1AA",
                    "\tSW1A1AA", "SW1A-1AA"})
    void addresses_shouldReturnNotFoundForPostcodeContainingSpacesOrSpecialCharacters(
            String postcode) throws Exception {
        mockMvc.perform(get("/address-lookup-api/addresses").queryParam("postcode", postcode))
                .andExpect(status().isNotFound())
                .andExpect(status().reason("Address not found"));
        verifyNoInteractions(addressLookupService);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                    " SW1A1AA", "SW1A 1AA", "SW1A1AA ", "12345", "SW1A@1AA",
                    "SW1A1AAX", "\tSW1A1AA", "SW1A-1AA"})
    void multipleAddresses_shouldReturnEmptyListForInvalidPostcode(String postcode)
            throws Exception {
        mockMvc.perform(
                get("/multiple-addresses/{postcode}", postcode))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
        verifyNoInteractions(addressLookupService);
    }

    @Test
    void postcode_databaseErrorReturnsNotFoundWithAnEmptyBodyAndIsLogged(CapturedOutput output)
            throws Exception {
        when(addressLookupService.lookupLegacyAddressByPostcode("SW1A1AA"))
                .thenThrow(new DataAccessResourceFailureException("database is down"));

        mockMvc.perform(get("/postcode/{postcode}", "SW1A1AA"))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist("Content-Type"))
                .andExpect(content().string(""));

        assertThat(output)
                .contains(
                        ERROR_EVENT, DATABASE_ERROR_MESSAGE, "SW1A1AA", "/postcode/{postcode}");
    }

    @Test
    void multipleAddresses_databaseErrorReturnsNotFoundWithAnEmptyBodyAndIsLogged(
            CapturedOutput output) throws Exception {
        when(addressLookupService.lookupLegacyAddressesByPostcode("SW1A1AA"))
                .thenThrow(new DataAccessResourceFailureException("database is down"));

        mockMvc.perform(get("/multiple-addresses/{postcode}", "SW1A1AA"))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist("Content-Type"))
                .andExpect(content().string(""));

        assertThat(output)
                .contains(
                        ERROR_EVENT,
                        DATABASE_ERROR_MESSAGE,
                        "SW1A1AA",
                        "/multiple-addresses/{postcode}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/postcode/{postcode}", "/multiple-addresses/{postcode}"})
    void repositoryErrorReturnsNotFoundWithAnEmptyBodyAndIsLogged(
            String pathPattern, CapturedOutput output) throws Exception {
        RoyalMailAddressLookupRepository repository = mock(RoyalMailAddressLookupRepository.class);
        DataAccessResourceFailureException databaseError =
                new DataAccessResourceFailureException("database is down");
        if (pathPattern.equals("/postcode/{postcode}")) {
            when(repository.findFirstByNormalizedPostcode("SW1A1AA", EXCLUDE_NOT_YET_BUILT))
                    .thenThrow(databaseError);
        } else {
            when(repository.findByNormalizedPostcode("SW1A1AA", EXCLUDE_NOT_YET_BUILT))
                    .thenThrow(databaseError);
        }
        AddressLookupService realService =
                new AddressLookupService(
                        repository,
                        mock(LegacyAddressMapper.class),
                        mock(RoyalMailAddressMapper.class), EXCLUDE_NOT_YET_BUILT);
        MockMvc mockMvcWithRealService =
                MockMvcBuilders.standaloneSetup(new AddressLookupController(realService))
                        .setControllerAdvice(new LegacyLookupExceptionHandler())
                        .build();

        mockMvcWithRealService
                .perform(get(pathPattern, "SW1A1AA"))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist("Content-Type"))
                .andExpect(content().string(""));

        assertThat(output).contains(ERROR_EVENT, DATABASE_ERROR_MESSAGE, "SW1A1AA", pathPattern);
    }

    @Test
    void addresses_databaseErrorIsPassedOnToSpringAsBefore() {
        DataAccessResourceFailureException databaseError =
                new DataAccessResourceFailureException("database is down");
        when(addressLookupService.lookupByPostcode("SW1A1AA")).thenThrow(databaseError);
        MockHttpServletRequestBuilder addressesRequest =
                get("/address-lookup-api/addresses").queryParam("postcode", "SW1A1AA");

        ServletException thrown =
                assertThrows(ServletException.class, () -> mockMvc.perform(addressesRequest));

        assertThat(thrown).hasCause(databaseError);
    }

    @Test
    void healthcheckReturnsOkWithAnEmptyBodyWithoutCheckingTheDatabase() throws Exception {
        mockMvc.perform(get("/healthcheck"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Content-Type"))
                .andExpect(content().string(""));
        verifyNoInteractions(addressLookupService);
    }

    private static RoyalMailAddressLookup addressWithLocality(String dependentLocality) {
        RoyalMailAddressLookup address = new RoyalMailAddressLookup();
        setField(address, "postcode", "SY1 1EB");
        setField(address, "thoroughfare", "ST. MARYS STREET");
        setField(address, "dependentLocality", dependentLocality);
        setField(address, "postTown", "SHREWSBURY");
        return address;
    }
}
