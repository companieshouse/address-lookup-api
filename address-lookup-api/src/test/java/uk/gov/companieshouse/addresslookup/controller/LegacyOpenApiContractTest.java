package uk.gov.companieshouse.addresslookup.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.dialect.Dialects;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mapstruct.factory.Mappers;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;
import uk.gov.companieshouse.addresslookup.entity.RoyalMailAddressLookup;
import uk.gov.companieshouse.addresslookup.mapper.LegacyAddressMapper;
import uk.gov.companieshouse.addresslookup.mapper.RoyalMailAddressMapper;
import uk.gov.companieshouse.addresslookup.repository.RoyalMailAddressLookupRepository;
import uk.gov.companieshouse.addresslookup.service.AddressLookupService;

class LegacyOpenApiContractTest {

    private static final String SPECIFICATION = "classpath:contract/openapi.yaml";
    private static final String SINGLE_PATH = "/postcode/{postcode}";
    private static final String MULTIPLE_PATH = "/multiple-addresses/{postcode}";
    private static final YAMLMapper YAML_MAPPER = new YAMLMapper();
    private static final JsonNode CONTRACT = loadContract();
    private static final SchemaRegistry SCHEMAS =
            SchemaRegistry.withDialect(Dialects.getOpenApi31());

    private RoyalMailAddressLookupRepository repository;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        repository = mock(RoyalMailAddressLookupRepository.class);
        AddressLookupService service =
                new AddressLookupService(
                        repository,
                        Mappers.getMapper(LegacyAddressMapper.class),
                        Mappers.getMapper(RoyalMailAddressMapper.class),
                        true);
        mockMvc =
                MockMvcBuilders.standaloneSetup(new AddressLookupController(service))
                        .setControllerAdvice(new LegacyLookupExceptionHandler())
                        .build();
    }

    @Test
    void validatesSingleAndMultipleAddressResponses() throws Exception {
        RoyalMailAddressLookup address = new RoyalMailAddressLookup();
        ReflectionTestUtils.setField(address, "organisationName", "COMPANIES HOUSE");
        ReflectionTestUtils.setField(address, "departmentName", "TEAM ATLAS");
        ReflectionTestUtils.setField(address, "postcode", "SY1 1EB");
        ReflectionTestUtils.setField(address, "buildingNumber", 10);
        ReflectionTestUtils.setField(address, "thoroughfare", "ST. MARYS STREET");
        ReflectionTestUtils.setField(address, "dependentThoroughfare", "THE MEWS");
        ReflectionTestUtils.setField(address, "postTown", "SHREWSBURY");
        when(repository.findFirstByNormalizedPostcode("SY11EB", true)).thenReturn(Optional.of(address));
        when(repository.findByNormalizedPostcode("SY11EB", true)).thenReturn(List.of(address));

        MvcResult single = mockMvc.perform(get(SINGLE_PATH, "SY11EB")).andReturn();
        assertResponseMatchesContract(SINGLE_PATH, 200, single);
        MvcResult multiple = mockMvc.perform(get(MULTIPLE_PATH, "SY11EB")).andReturn();
        assertResponseMatchesContract(MULTIPLE_PATH, 200, multiple);
        assertFalse(YAML_MAPPER.readTree(multiple.getResponse().getContentAsString()).isEmpty());
    }

    @Test
    void validatesAnEmptyMultipleAddressResponse() throws Exception {
        for (String postcode : List.of("ZZ11ZZ", "INVALID")) {
            MvcResult result = mockMvc.perform(get(MULTIPLE_PATH, postcode)).andReturn();
            assertResponseMatchesContract(MULTIPLE_PATH, 200, result);
            assertEquals("[]", result.getResponse().getContentAsString());
        }
    }

    @Test
    void validatesEmptyNotFoundResponses() throws Exception {
        assertResponseMatchesContract(
                SINGLE_PATH, 404, mockMvc.perform(get(SINGLE_PATH, "INVALID")).andReturn());
        assertResponseMatchesContract(
                SINGLE_PATH, 404, mockMvc.perform(get(SINGLE_PATH, "ZZ11ZZ")).andReturn());

        DataAccessResourceFailureException databaseError =
                new DataAccessResourceFailureException("database is down");
        when(repository.findFirstByNormalizedPostcode("SY11EB", true)).thenThrow(databaseError);
        when(repository.findByNormalizedPostcode("SY11EB", true)).thenThrow(databaseError);
        assertResponseMatchesContract(
                SINGLE_PATH, 404, mockMvc.perform(get(SINGLE_PATH, "SY11EB")).andReturn());
        assertResponseMatchesContract(
                MULTIPLE_PATH, 404, mockMvc.perform(get(MULTIPLE_PATH, "SY11EB")).andReturn());
    }

    @Test
    void validatesMissingPostcodeResponses() throws Exception {
        assertResponseMatchesContract(
                "/postcode/", 404, mockMvc.perform(get("/postcode/")).andReturn());
        assertResponseMatchesContract(
                "/multiple-addresses/",
                404,
                mockMvc.perform(get("/multiple-addresses/")).andReturn());
    }

    @Test
    void detectsAResponseMissingTheRequiredPostTownField() throws Exception {
        RoyalMailAddressLookup address = new RoyalMailAddressLookup();
        ReflectionTestUtils.setField(address, "postcode", "SY1 1EB");
        ReflectionTestUtils.setField(address, "thoroughfare", "ST. MARYS STREET");
        ReflectionTestUtils.setField(address, "postTown", "SHREWSBURY");
        when(repository.findFirstByNormalizedPostcode("SY11EB", true)).thenReturn(Optional.of(address));

        MvcResult actual = mockMvc.perform(get(SINGLE_PATH, "SY11EB")).andReturn();
        assertResponseMatchesContract(SINGLE_PATH, 200, actual);
        ObjectNode changed =
                assertInstanceOf(
                        ObjectNode.class,
                        YAML_MAPPER.readTree(actual.getResponse().getContentAsString()));
        changed.set("town", changed.remove("postTown"));

        assertFalse(responseSchema(SINGLE_PATH, 200).validate(changed).isEmpty());
    }

    @Test
    void validatesHealthcheckAgainstTheDocumentedLegacyOperation() throws Exception {
        MvcResult result = mockMvc.perform(get("/healthcheck")).andReturn();
        assertEquals(200, result.getResponse().getStatus());
        assertEquals("", result.getResponse().getContentAsString());
        assertNull(result.getResponse().getContentType());
        JsonNode documented = CONTRACT.path("paths").path("/healthcheck").path("get")
                .path("responses").path("204");
        assertFalse(documented.isMissingNode(), "/healthcheck 204 is no longer documented");
    }

    private static void assertResponseMatchesContract(
            String operationPath, int expectedStatus, MvcResult result)
            throws Exception {
        int status = result.getResponse().getStatus();
        assertEquals(expectedStatus, status, operationPath + " returned the wrong status");
        JsonNode response =
                CONTRACT.path("paths")
                        .path(operationPath)
                        .path("get")
                        .path("responses")
                        .path(Integer.toString(status));
        assertFalse(response.isMissingNode(), operationPath + " does not document HTTP " + status);
        if (response.has("$ref")) {
            response = CONTRACT.at(response.path("$ref").asString().substring(1));
        }
        assertFalse(response.isMissingNode(), operationPath + " references a missing response");

        String body = result.getResponse().getContentAsString();
        if (!response.has("content")) {
            assertEquals("", body, operationPath + " must have an empty body");
            assertNull(result.getResponse().getContentType(), operationPath);
            return;
        }

        JsonNode content = response.path("content");
        String mediaType = content.has("application/json") ? "application/json" : "text/plain";
        assertTrue(content.has(mediaType), operationPath + " has an undocumented media type");
        assertNotNull(result.getResponse().getContentType(), operationPath);
        assertTrue(
                MediaType.parseMediaType(result.getResponse().getContentType())
                        .isCompatibleWith(MediaType.parseMediaType(mediaType)),
                operationPath + " has the wrong Content-Type");

        JsonNode headers = response.path("headers");
        if (headers.isObject()) {
            headers.properties().forEach(
                    header -> {
                        String actual = result.getResponse().getHeader(header.getKey());
                        assertNotNull(actual, operationPath + " is missing " + header.getKey());
                        String expected = header.getValue().path("schema").path("const").asString();
                        if ("Content-Type".equalsIgnoreCase(header.getKey())) {
                            assertEquals(
                                    MediaType.parseMediaType(expected),
                                    MediaType.parseMediaType(actual));
                        } else {
                            assertEquals(expected, actual);
                        }
                    });
        }

        if ("text/plain".equals(mediaType)) {
            assertEquals(content.path(mediaType).path("schema").path("const").asString(), body);
            return;
        }

        Schema schema = responseSchema(operationPath, status);
        assertTrue(
                schema.validate(body, InputFormat.JSON).isEmpty(),
                () -> operationPath + ": " + schema.validate(body, InputFormat.JSON));
    }

    private static Schema responseSchema(String operationPath, int status) {
        String pointer =
                "/paths/"
                        + operationPath.replace("~", "~0").replace("/", "~1")
                        + "/get/responses/"
                        + status
                        + "/content/application~1json/schema";
        return SCHEMAS.getSchema(SchemaLocation.of(SPECIFICATION + "#" + pointer));
    }

    private static JsonNode loadContract() {
        try (InputStream input =
                LegacyOpenApiContractTest.class.getResourceAsStream("/contract/openapi.yaml")) {
            if (input == null) {
                throw new IllegalStateException(
                        "/contract/openapi.yaml is missing from test resources "
                                + "(copied from address-lookup-api/docs/openapi.yaml by the pom testResource)");
            }
            return YAML_MAPPER.readTree(input);
        } catch (IOException exception) {
            throw new UncheckedIOException(
                    "Cannot read /contract/openapi.yaml from test resources "
                            + "(copied from address-lookup-api/docs/openapi.yaml by the pom testResource)",
                    exception);
        }
    }
}
