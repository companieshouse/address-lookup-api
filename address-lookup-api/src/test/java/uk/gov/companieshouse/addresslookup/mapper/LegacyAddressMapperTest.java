package uk.gov.companieshouse.addresslookup.mapper;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.lenient;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mapstruct.factory.Mappers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.companieshouse.addresslookup.entity.RoyalMailAddressLookup;
import uk.gov.companieshouse.addresslookup.model.LegacyAddress;

@ExtendWith(MockitoExtension.class)
class LegacyAddressMapperTest {

    private static final String ENGLAND = "GB-ENG";

    private final LegacyAddressMapper mapper = Mappers.getMapper(LegacyAddressMapper.class);

    @Mock private RoyalMailAddressLookup address;

    @Test
    void mapperUsesNamedTypeSafeMethodsAndHasNoDuplicateJoin() throws IOException {
        String source = Files.readString(
                Path.of("src/main/java/uk/gov/companieshouse/addresslookup/mapper/LegacyAddressMapper.java"));

        assertFalse(source.contains("expression = \"java("));
        assertFalse(Pattern.compile("default\\s+String\\s+join\\s*\\(").matcher(source).find());
        assertTrue(source.contains("qualifiedByName = \"premise\""));
        assertTrue(source.contains("qualifiedByName = \"addressLine1\""));
        assertTrue(source.contains("qualifiedByName = \"addressLine2\""));
        assertTrue(source.contains("qualifiedByName = \"streetOrLocality\""));
        assertTrue(source.contains("@Named(\"premise\")"));
        assertTrue(source.contains("@Named(\"addressLine1\")"));
        assertTrue(source.contains("@Named(\"addressLine2\")"));
        assertTrue(source.contains("@Named(\"streetOrLocality\")"));
        assertTrue(source.contains("@Mapping(target = \"premise\", ignore = true)"));
    }

    static Stream<Arguments> layouts() {
        return Stream.of(
                // organization, department, sub, name, number, expected premise, expected line 1
                Arguments.of(null, null, null, null, null, "", "HIGH STREET"),
                Arguments.of(null, null, null, null, 14, "14", "HIGH STREET"),
                Arguments.of(null, null, null, "UNIT R2", null, "UNIT R2", "HIGH STREET"),
                Arguments.of(null, null, null, "UNIT R2", 33, "UNIT R2", "33 HIGH STREET"),
                Arguments.of(null, null, "FLAT 2", null, null, "FLAT 2", "HIGH STREET"),
                Arguments.of(null, null, "FLAT 2", null, 40, "FLAT 2", "40 HIGH STREET"),
                Arguments.of(null, null, "101", "GREEN COURT", null, "101 GREEN COURT", "HIGH STREET"),
                Arguments.of(null, null,
                        "FLAT 1",
                        "SOVEREIGN HOUSE",
                        16,
                        "FLAT 1 SOVEREIGN HOUSE",
                        "16 HIGH STREET"),
                Arguments.of("COMPANIES HOUSE", null, null, null, null, "COMPANIES HOUSE", "HIGH STREET"),
                Arguments.of("COMPANIES HOUSE", null, null, null, 14, "COMPANIES HOUSE, 14", "HIGH STREET"),
                Arguments.of("COMPANIES HOUSE", null, null, "UNIT R2", null, "COMPANIES HOUSE, UNIT R2", "HIGH STREET"),
                Arguments.of("COMPANIES HOUSE", null, null, "UNIT R2", 33, "COMPANIES HOUSE, UNIT R2", "33 HIGH STREET"),
                Arguments.of("COMPANIES HOUSE", null, "FLAT 2", null, null, "COMPANIES HOUSE, FLAT 2", "HIGH STREET"),
                Arguments.of("COMPANIES HOUSE", null, "FLAT 2", null, 40, "COMPANIES HOUSE, FLAT 2", "40 HIGH STREET"),
                Arguments.of("COMPANIES HOUSE", null, "101", "GREEN COURT", null, "COMPANIES HOUSE, 101 GREEN COURT",
                        "HIGH STREET"),
                Arguments.of("COMPANIES HOUSE", null,
                        "FLAT 1",
                        "SOVEREIGN HOUSE",
                        16,
                        "COMPANIES HOUSE, FLAT 1 SOVEREIGN HOUSE",
                        "16 HIGH STREET"));
    }

    @ParameterizedTest
    @MethodSource("layouts")
    void mapsPremiseAndAddressLine1ByComponentCombination(
            String organization, String department, String sub, String name, Integer number, String premise, String line1) {
        when(address.getOrganisationName()).thenReturn(organization);
        when(address.getDepartmentName()).thenReturn(department);
        when(address.getSubBuildingName()).thenReturn(sub);
        when(address.getBuildingName()).thenReturn(name);
        when(address.getBuildingNumber()).thenReturn(number);
        when(address.getThoroughfare()).thenReturn("HIGH STREET");

        LegacyAddress legacy = mapper.toLegacyAddress(address, ENGLAND);

        assertAll(
                () -> assertEquals(premise, legacy.premise()),
                () -> assertEquals(line1, legacy.addressLine1()));
    }

    @Test
    void premiseIsEmptyWhenBothComponentsAreAbsent() {
        when(address.getSubBuildingName()).thenReturn(null);
        when(address.getBuildingNumber()).thenReturn(null);

        assertEquals("", mapper.toPremise(address));
    }

    static Stream<Arguments> organisationAndDepartmentPremises() {
        return Stream.of(
                Arguments.of("COMPANIES HOUSE", "LEGAL DEPARTMENT", "COMPANIES HOUSE, LEGAL DEPARTMENT"),
                Arguments.of(null, "LEGAL DEPARTMENT", "LEGAL DEPARTMENT"),
                Arguments.of("COMPANIES HOUSE", null, "COMPANIES HOUSE"));
    }

    @ParameterizedTest
    @MethodSource("organisationAndDepartmentPremises")
    void legacyAddressMappingPremiseUsesOrganisationAndDepartment(
            String organisation, String department, String expectedPremise) {
        when(address.getOrganisationName()).thenReturn(organisation);
        when(address.getDepartmentName()).thenReturn(department);
        when(address.getBuildingNumber()).thenReturn(null);

        assertEquals(expectedPremise, mapper.toLegacyAddress(address, ENGLAND).premise());
    }

    @Test
    void legacyAddressMappingIncludesPremise() {
        when(address.getBuildingName()).thenReturn("SOVEREIGN HOUSE");

        assertEquals("SOVEREIGN HOUSE", mapper.toLegacyAddress(address, ENGLAND).premise());
    }

    @Test
    void legacyAddressMappingWithoutPremiseLeavesItNull() {
        assertNull(mapper.toLegacyAddressWithoutPremise(address, ENGLAND).premise());
    }

    @Test
    void legacyAddressMappingReturnsNullForNullInput() {
        assertAll(
                () -> assertNull(mapper.toLegacyAddress(null, null)),
                () -> assertNull(mapper.toLegacyAddressWithoutPremise(null, null)));
    }

    @Test
    void addressLine1IncludesDependentThoroughfareWithThoroughfare() {
        when(address.getThoroughfare()).thenReturn("HIGH STREET");
        when(address.getDependentThoroughfare()).thenReturn("UPPER");

        LegacyAddress legacy = mapper.toLegacyAddress(address, ENGLAND);

        assertEquals("UPPER, HIGH STREET", legacy.addressLine1());

    }

    @Test
    void addressLine1IncludesDependentThoroughfareWithThoroughfareAndDependentLocality() {
        when(address.getThoroughfare()).thenReturn("HIGH STREET");
        when(address.getDependentThoroughfare()).thenReturn("UPPER");
        when(address.getDependentLocality()).thenReturn("RIVERSIDE");

        LegacyAddress legacy = mapper.toLegacyAddress(address, ENGLAND);

        assertEquals("UPPER, HIGH STREET", legacy.addressLine1());

    }

    @Test
    void addressLine1WithOnlyDependentThoroughfareResultsBlank() {
        lenient().when(address.getDependentThoroughfare()).thenReturn("UPPER");

        LegacyAddress legacy = mapper.toLegacyAddress(address, ENGLAND);

        assertEquals("", legacy.addressLine1());

    }

    @Test
    void addressLine1IncludesDependentThoroughfareWithoutThoroughfare() {
        when(address.getThoroughfare()).thenReturn(null);
        lenient().when(address.getDependentThoroughfare()).thenReturn("UPPER");
        when(address.getDependentLocality()).thenReturn("RIVERSIDE");

        LegacyAddress legacy = mapper.toLegacyAddress(address, ENGLAND);

        assertEquals("RIVERSIDE", legacy.addressLine1());
        assertEquals("", legacy.addressLine2());

    }

    @Test
    void addressLine1IncludesDependentThoroughfareWithThoroughfareAndNumberInPremise() {

        when(address.getSubBuildingName()).thenReturn("101");
        when(address.getBuildingName()).thenReturn("GREEN COURT");
        when(address.getBuildingNumber()).thenReturn(null);
        when(address.getThoroughfare()).thenReturn("HIGH STREET");
        when(address.getDependentThoroughfare()).thenReturn("UPPER");

        LegacyAddress legacy = mapper.toLegacyAddress(address, ENGLAND);

        assertEquals("101 GREEN COURT", legacy.premise());
        assertEquals("UPPER, HIGH STREET", legacy.addressLine1());

    }

    @Test
    void addressLine1IncludesDependentThoroughfareWithThoroughfareAndBuildingNumber() {

        when(address.getBuildingName()).thenReturn("UNIT R2");
        when(address.getBuildingNumber()).thenReturn(33);
        when(address.getThoroughfare()).thenReturn("HIGH STREET");
        when(address.getDependentThoroughfare()).thenReturn("UPPER");

        LegacyAddress legacy = mapper.toLegacyAddress(address, ENGLAND);

        assertEquals("UNIT R2", legacy.premise());
        assertEquals("33 UPPER, HIGH STREET", legacy.addressLine1());

    }

    @Test
    void legacyAddressMappingIncludesDependentThoroughfareAndIgnoresDoubleDependentLocality() {
        when(address.getThoroughfare()).thenReturn("HIGH STREET");
        when(address.getDependentLocality()).thenReturn("RIVERSIDE");

        LegacyAddress legacy = mapper.toLegacyAddress(address, ENGLAND);
        LegacyAddress withoutPremise = mapper.toLegacyAddressWithoutPremise(address, ENGLAND);

        assertAll(
                () -> assertEquals("HIGH STREET", legacy.addressLine1()),
                () -> assertEquals("RIVERSIDE", legacy.addressLine2()),
                () -> assertEquals("HIGH STREET", withoutPremise.addressLine1()),
                () -> assertEquals("RIVERSIDE", withoutPremise.addressLine2()));
        verify(address).getDependentThoroughfare();
        verify(address, never()).getDoubleDependentLocality();
    }

    static Stream<Arguments> noStreetLayouts() {
        return Stream.of(
                // name, number, dependent locality, expected line 1, expected line 2
                Arguments.of(null, 5, "KINGS NORTON", "KINGS NORTON", ""),
                Arguments.of("ROSE COTTAGE", 5, "KINGS NORTON", "5 KINGS NORTON", ""),
                Arguments.of("ROSE COTTAGE", null, "KINGS NORTON", "KINGS NORTON", ""),
                Arguments.of("ROSE COTTAGE", null, null, "", ""));
    }

    @ParameterizedTest
    @MethodSource("noStreetLayouts")
    void legacyAddressMappingUsesDependentLocalityWhenStreetIsBlank(
            String name, Integer number, String locality, String line1, String line2) {
        when(address.getBuildingName()).thenReturn(name);
        when(address.getBuildingNumber()).thenReturn(number);
        when(address.getThoroughfare()).thenReturn(" ");
        when(address.getDependentLocality()).thenReturn(locality);

        LegacyAddress legacy = mapper.toLegacyAddress(address, ENGLAND);

        assertAll(
                () -> assertEquals(line1, legacy.addressLine1()),
                () -> assertEquals(line2, legacy.addressLine2()));
    }

    @Test
    void legacyAddressMappingWithoutPremiseUsesDependentLocalityWhenStreetIsBlank() {
        when(address.getThoroughfare()).thenReturn(null);
        when(address.getDependentLocality()).thenReturn("KINGS NORTON");

        LegacyAddress withoutPremise = mapper.toLegacyAddressWithoutPremise(address, ENGLAND);

        assertAll(
                () -> assertEquals("KINGS NORTON", withoutPremise.addressLine1()),
                () -> assertEquals("", withoutPremise.addressLine2()));
    }

    @Test
    void legacyAddressLinesAreEmptyWhenComponentsAreAbsent() {
        LegacyAddress legacy = mapper.toLegacyAddress(address, ENGLAND);
        LegacyAddress withoutPremise = mapper.toLegacyAddressWithoutPremise(address, ENGLAND);

        assertAll(
                () -> assertEquals("", legacy.addressLine1()),
                () -> assertEquals("", legacy.addressLine2()),
                () -> assertEquals("", withoutPremise.addressLine1()),
                () -> assertEquals("", withoutPremise.addressLine2()));
    }

    @Test
    void legacyAddressMappingUsesTheGivenCountryAndNotTheOsCountryColumn() {
        LegacyAddress legacy = mapper.toLegacyAddress(address, "GB-SCT");
        LegacyAddress withoutPremise = mapper.toLegacyAddressWithoutPremise(address, null);

        assertAll(
                () -> assertEquals("GB-SCT", legacy.country()),
                () -> assertNull(withoutPremise.country()));
        verify(address, never()).getCountry();
    }
}
