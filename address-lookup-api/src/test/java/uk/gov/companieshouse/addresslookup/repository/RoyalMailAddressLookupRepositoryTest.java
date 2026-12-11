package uk.gov.companieshouse.addresslookup.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

class RoyalMailAddressLookupRepositoryTest {

    @Test
    void exposesOnlyTheSpringDataRepositoryMarkerRatherThanJpaCrudOperations() {
        assertTrue(Repository.class.isAssignableFrom(RoyalMailAddressLookupRepository.class));
        assertFalse(JpaRepository.class.isAssignableFrom(RoyalMailAddressLookupRepository.class));
    }

    @Test
    void queriesQualifiedAddressLookupView() throws NoSuchMethodException {
        Query query = queryFor("findByNormalizedPostcode", String.class, boolean.class);

        assertTrue(query.value().contains("FROM address_lookup.address_lookup"));
        assertTrue(query.value().contains(":excludeNotYetBuilt = false"));
        assertTrue(query.value().contains("description <> 'Not Yet Built'"));
        assertTrue(query.value().contains("ORDER BY buildingnumber, buildingname, organisationname, udprn, address_source"));
        assertFalse(query.value().contains("matchedaddressfeaturetype"));
        assertFalse(query.value().contains("FROM royalmail_address_lookup"));
    }

    @Test
    void singleAddressQueryReturnsOptionalAndUsesTheSameFilterAndStableOrder()
            throws NoSuchMethodException {
        Method method = RoyalMailAddressLookupRepository.class.getMethod(
                "findFirstByNormalizedPostcode", String.class, boolean.class);
        Query query = method.getAnnotation(Query.class);

        assertEquals(Optional.class, method.getReturnType());
        assertTrue(query.nativeQuery());
        assertTrue(query.value().contains("FROM address_lookup.address_lookup"));
        assertTrue(query.value().contains(":excludeNotYetBuilt = false"));
        assertTrue(query.value().contains("description <> 'Not Yet Built'"));
        assertTrue(query.value().contains("ORDER BY buildingnumber, buildingname, organisationname, udprn, address_source"));
        assertTrue(query.value().matches("(?is).*\\bLIMIT\\s+1\\s*$"));
    }

    @Test
    void repositoryDeclaresOnlyTheTwoLookupOperations() {
        List<String> declaredMethods = java.util.Arrays.stream(
                        RoyalMailAddressLookupRepository.class.getDeclaredMethods())
                .map(Method::getName)
                .sorted()
                .toList();

        assertEquals(List.of("findByNormalizedPostcode", "findFirstByNormalizedPostcode"), declaredMethods);
    }

    private static Query queryFor(String methodName, Class<?>... parameterTypes)
            throws NoSuchMethodException {
        return RoyalMailAddressLookupRepository.class
                .getMethod(methodName, parameterTypes)
                .getAnnotation(Query.class);
    }
}
