package uk.gov.companieshouse.addresslookup.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import uk.gov.companieshouse.addresslookup.entity.RoyalMailAddressLookup;
import uk.gov.companieshouse.addresslookup.mapper.LegacyAddressMapper;
import uk.gov.companieshouse.addresslookup.mapper.RoyalMailAddressMapper;
import uk.gov.companieshouse.addresslookup.model.LegacyAddress;
import uk.gov.companieshouse.addresslookup.repository.RoyalMailAddressLookupRepository;

@ExtendWith(MockitoExtension.class)
class AddressLookupServiceTest {

    private static final boolean EXCLUDE_NOT_YET_BUILT = false;

    @Mock private RoyalMailAddressLookupRepository repository;

    @Mock private LegacyAddressMapper legacyAddressMapper;

    @Mock private RoyalMailAddressMapper royalMailAddressMapper;

    private AddressLookupService service;

    @BeforeEach
    void setUp() {
        service = new AddressLookupService(repository, legacyAddressMapper, royalMailAddressMapper, EXCLUDE_NOT_YET_BUILT);
    }

    @Test
    void lookupByPostcodeMapsTheRepositoryResults() {
        when(repository.findByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT)).thenReturn(List.of());
        when(royalMailAddressMapper.toDtos(List.of())).thenReturn(List.of());

        assertEquals(List.of(), service.lookupByPostcode("AB12CD"));

        verify(royalMailAddressMapper).toDtos(List.of());
    }

    @Test
    void forwardsTheConfiguredExclusionFlagToTheRepository() {
        AddressLookupService flagEnabledService =
                new AddressLookupService(
                        repository, legacyAddressMapper, royalMailAddressMapper, true);
        when(repository.findByNormalizedPostcode("AB12CD", true)).thenReturn(List.of());

        assertEquals(List.of(), flagEnabledService.lookupLegacyAddressesByPostcode("AB12CD"));

        verify(repository).findByNormalizedPostcode("AB12CD", true);
    }

    @Test
    void lookupNormalizesLowercasePostcode() {
        when(repository.findByNormalizedPostcode("WF27QD", EXCLUDE_NOT_YET_BUILT)).thenReturn(List.of());

        assertEquals(List.of(), service.lookupLegacyAddressesByPostcode("wf27qd"));

        verify(repository).findByNormalizedPostcode("WF27QD", EXCLUDE_NOT_YET_BUILT);
    }

    @Test
    void lookupLegacyAddressesMapsEachRepositoryResult() {
        RoyalMailAddressLookup address = mock(RoyalMailAddressLookup.class);
        LegacyAddress expected =
                new LegacyAddress("AB1 2CD", "Address", null, null, "Town", "GB-SCT");
        when(repository.findByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT)).thenReturn(List.of(address));
        when(legacyAddressMapper.toLegacyAddress(address, "GB-SCT")).thenReturn(expected);

        assertEquals(List.of(expected), service.lookupLegacyAddressesByPostcode("AB12CD"));
    }

    @Test
    void lookupLegacyAddressesUsesPostcodeFallbackForEachAddress() {
        RoyalMailAddressLookup firstAddress = mock(RoyalMailAddressLookup.class);
        RoyalMailAddressLookup secondAddress = mock(RoyalMailAddressLookup.class);
        LegacyAddress legacyAddress = new LegacyAddress("DG8 9JA", "1", "Street", "", "Town", "");
        when(repository.findByNormalizedPostcode("DG89JA", EXCLUDE_NOT_YET_BUILT))
                .thenReturn(List.of(firstAddress, secondAddress));
        when(legacyAddressMapper.toLegacyAddress(firstAddress, "")).thenReturn(legacyAddress);
        when(legacyAddressMapper.toLegacyAddress(secondAddress, "")).thenReturn(legacyAddress);

        service.lookupLegacyAddressesByPostcode("dg89ja");

        verify(legacyAddressMapper).toLegacyAddress(firstAddress, "");
        verify(legacyAddressMapper).toLegacyAddress(secondAddress, "");
    }

    @Test
    void lookupLegacyAddressesResolvesCountrySeparatelyForEachAddress() {
        RoyalMailAddressLookup englishAddress = mock(RoyalMailAddressLookup.class);
        RoyalMailAddressLookup scottishAddress = mock(RoyalMailAddressLookup.class);
        RoyalMailAddressLookup unmatchedAddress = mock(RoyalMailAddressLookup.class);
        LegacyAddress english =
                new LegacyAddress("TD15 1UY", "BOUNDARY HOUSE", null, null, null, "GB-ENG");
        LegacyAddress scottish =
                new LegacyAddress("TD15 1UY", "BORDER COTTAGE", null, null, null, "GB-SCT");
        LegacyAddress unmatched = new LegacyAddress("TD15 1UY", "OTHER", null, null, null, "");
        when(englishAddress.getCountry()).thenReturn("England");
        when(scottishAddress.getCountry()).thenReturn("Scotland");
        when(repository.findByNormalizedPostcode("TD151UY", EXCLUDE_NOT_YET_BUILT))
                .thenReturn(List.of(englishAddress, scottishAddress, unmatchedAddress));
        when(legacyAddressMapper.toLegacyAddress(englishAddress, "GB-ENG")).thenReturn(english);
        when(legacyAddressMapper.toLegacyAddress(scottishAddress, "GB-SCT")).thenReturn(scottish);
        when(legacyAddressMapper.toLegacyAddress(unmatchedAddress, "")).thenReturn(unmatched);

        assertEquals(
                List.of(english, scottish, unmatched),
                service.lookupLegacyAddressesByPostcode("TD151UY"));
    }

    @Test
    void lookupLegacyAddressesLeavesOutAddressesWithABlankPremise() {
        RoyalMailAddressLookup withPremise = mock(RoyalMailAddressLookup.class);
        RoyalMailAddressLookup emptyPremise = mock(RoyalMailAddressLookup.class);
        RoyalMailAddressLookup blankPremise = mock(RoyalMailAddressLookup.class);
        RoyalMailAddressLookup nullPremise = mock(RoyalMailAddressLookup.class);
        LegacyAddress expected = new LegacyAddress("AB1 2CD", "1", "Street", "", "Town", "GB-SCT");
        when(repository.findByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT))
                .thenReturn(List.of(withPremise, emptyPremise, blankPremise, nullPremise));
        when(legacyAddressMapper.toLegacyAddress(withPremise, "GB-SCT")).thenReturn(expected);
        when(legacyAddressMapper.toLegacyAddress(emptyPremise, "GB-SCT"))
                .thenReturn(new LegacyAddress("AB1 2CD", "", "Street", "", "Town", "GB-SCT"));
        when(legacyAddressMapper.toLegacyAddress(blankPremise, "GB-SCT"))
                .thenReturn(new LegacyAddress("AB1 2CD", " ", "Street", "", "Town", "GB-SCT"));
        when(legacyAddressMapper.toLegacyAddress(nullPremise, "GB-SCT"))
                .thenReturn(new LegacyAddress("AB1 2CD", null, "Street", "", "Town", "GB-SCT"));

        assertEquals(List.of(expected), service.lookupLegacyAddressesByPostcode("AB12CD"));
    }

    @Test
    void lookupLegacyAddressKeepsAnAddressWithoutAPremise() {
        RoyalMailAddressLookup address = mock(RoyalMailAddressLookup.class);
        LegacyAddress expected = new LegacyAddress("AB1 2CD", null, "Street", "", "Town", "GB-SCT");
        when(repository.findFirstByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT)).thenReturn(Optional.of(address));
        when(legacyAddressMapper.toLegacyAddressWithoutPremise(address, "GB-SCT"))
                .thenReturn(expected);

        assertEquals(Optional.of(expected), service.lookupLegacyAddressByPostcode("AB12CD"));
    }

    @Test
    void lookupLegacyAddressPassesNullCountryForABorderAreaPostcode() {
        RoyalMailAddressLookup address = mock(RoyalMailAddressLookup.class);
        when(repository.findFirstByNormalizedPostcode("DG89JA", EXCLUDE_NOT_YET_BUILT))
                .thenReturn(Optional.of(address));

        service.lookupLegacyAddressByPostcode("dg89ja");

        verify(legacyAddressMapper).toLegacyAddressWithoutPremise(address, null);
    }

    @Test
    void lookupLegacyAddressPrefersOsCountryForBorderPostcode() {
        RoyalMailAddressLookup address = mock(RoyalMailAddressLookup.class);
        when(address.getCountry()).thenReturn("Scotland");
        when(repository.findFirstByNormalizedPostcode("DG89JA", EXCLUDE_NOT_YET_BUILT))
                .thenReturn(Optional.of(address));

        service.lookupLegacyAddressByPostcode("dg89ja");

        verify(legacyAddressMapper).toLegacyAddressWithoutPremise(address, "GB-SCT");
    }

    @Test
    void lookupLegacyAddressMapsTheFirstResult() {
        RoyalMailAddressLookup address = mock(RoyalMailAddressLookup.class);
        RoyalMailAddressLookup secondAddress = mock(RoyalMailAddressLookup.class);
        LegacyAddress expected =
                new LegacyAddress("AB1 2CD", "Address", null, null, "Town", "GB-ENG");
        when(repository.findFirstByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT)).thenReturn(Optional.of(address));
        when(legacyAddressMapper.toLegacyAddressWithoutPremise(address, "GB-SCT"))
                .thenReturn(expected);

        assertEquals(Optional.of(expected), service.lookupLegacyAddressByPostcode("AB12CD"));

        verify(repository).findFirstByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT);
        verify(repository, never()).findByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT);
        verify(legacyAddressMapper, never()).toLegacyAddressWithoutPremise(secondAddress, "GB-SCT");
    }

    @Test
    void lookupLegacyAddressReturnsEmptyWhenNoResultsExist() {
        when(repository.findFirstByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT)).thenReturn(Optional.empty());

        assertEquals(Optional.empty(), service.lookupLegacyAddressByPostcode("AB12CD"));
        verify(repository).findFirstByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT);
    }

    @Test
    void retriesSerializationFailureOnceAndReturnsSuccessfulResult() {
        DataAccessException serializationFailure = dataAccessFailure("40001");
        when(repository.findByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT))
                .thenThrow(serializationFailure)
                .thenReturn(List.of());

        assertEquals(List.of(), service.lookupLegacyAddressesByPostcode("AB12CD"));

        verify(repository, times(2)).findByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT);
    }

    @Test
    void propagatesSecondSerializationFailureWithoutFurtherRetry() {
        DataAccessException firstFailure = dataAccessFailure("40001");
        DataAccessException secondFailure = dataAccessFailure("40001");
        when(repository.findByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT))
                .thenThrow(firstFailure)
                .thenThrow(secondFailure);

        DataAccessException thrown =
                assertThrows(
                        DataAccessException.class,
                        () -> service.lookupLegacyAddressesByPostcode("AB12CD"));

        assertSame(secondFailure, thrown);
        verify(repository, times(2)).findByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT);
    }

    @Test
    void doesNotRetryAnUnrelatedSqlState() {
        DataAccessException failure = dataAccessFailure("23505");
        when(repository.findByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT)).thenThrow(failure);

        DataAccessException thrown =
                assertThrows(
                        DataAccessException.class,
                        () -> service.lookupLegacyAddressesByPostcode("AB12CD"));

        assertSame(failure, thrown);
        verify(repository, times(1)).findByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT);
    }

    @Test
    void lookupLegacyAddressRetriesItsLimitedQueryOnceForSerializationFailure() {
        RoyalMailAddressLookup address = mock(RoyalMailAddressLookup.class);
        DataAccessException serializationFailure = dataAccessFailure("40001");
        LegacyAddress expected = new LegacyAddress("AB1 2CD", null, "Street", "", "Town", "GB-SCT");
        when(repository.findFirstByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT))
                .thenThrow(serializationFailure)
                .thenReturn(Optional.of(address));
        when(legacyAddressMapper.toLegacyAddressWithoutPremise(address, "GB-SCT"))
                .thenReturn(expected);

        assertEquals(Optional.of(expected), service.lookupLegacyAddressByPostcode("AB12CD"));
        verify(repository, times(2))
                .findFirstByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT);
    }

    @Test
    void lookupLegacyAddressDoesNotRetryItsLimitedQueryForAnUnrelatedSqlState() {
        DataAccessException failure = dataAccessFailure("23505");
        when(repository.findFirstByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT))
                .thenThrow(failure);

        DataAccessException thrown = assertThrows(
                DataAccessException.class, () -> service.lookupLegacyAddressByPostcode("AB12CD"));

        assertSame(failure, thrown);
        verify(repository, times(1))
                .findFirstByNormalizedPostcode("AB12CD", EXCLUDE_NOT_YET_BUILT);
    }

    private static DataAccessException dataAccessFailure(String sqlState) {
        SQLException sqlException = new SQLException("database failure", sqlState);
        return new DataAccessResourceFailureException(
                "database operation failed", new IllegalStateException(sqlException));
    }
}
