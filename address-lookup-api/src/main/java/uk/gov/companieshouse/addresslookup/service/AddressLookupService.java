package uk.gov.companieshouse.addresslookup.service;

import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import uk.gov.companieshouse.addresslookup.entity.RoyalMailAddressLookup;
import uk.gov.companieshouse.addresslookup.mapper.LegacyAddressMapper;
import uk.gov.companieshouse.addresslookup.mapper.LegacyCountry;
import uk.gov.companieshouse.addresslookup.mapper.RoyalMailAddressMapper;
import uk.gov.companieshouse.addresslookup.model.LegacyAddress;
import uk.gov.companieshouse.addresslookup.model.RoyalMailAddressDto;
import uk.gov.companieshouse.addresslookup.repository.RoyalMailAddressLookupRepository;

@Service
public class AddressLookupService {

    private final RoyalMailAddressLookupRepository royalMailAddressLookupRepository;
    private final LegacyAddressMapper legacyAddressMapper;
    private final RoyalMailAddressMapper royalMailAddressMapper;
    private final boolean excludeNotYetBuilt;

    public AddressLookupService(
            RoyalMailAddressLookupRepository royalMailAddressLookupRepository,
            LegacyAddressMapper legacyAddressMapper,
            RoyalMailAddressMapper royalMailAddressMapper,
            @Value("${exclude.not-yet-built}") boolean excludeNotYetBuilt) {
        this.royalMailAddressLookupRepository = royalMailAddressLookupRepository;
        this.legacyAddressMapper = legacyAddressMapper;
        this.royalMailAddressMapper = royalMailAddressMapper;
        this.excludeNotYetBuilt = excludeNotYetBuilt;
    }

    public List<RoyalMailAddressDto> lookupByPostcode(String postcode) {
        return royalMailAddressMapper.toDtos(findByPostcode(postcode));
    }

    public List<LegacyAddress> lookupLegacyAddressesByPostcode(String postcode) {
        String normalizedPostcode = normalizePostcode(postcode);
        return findByPostcode(postcode).stream()
                .map(address -> legacyAddressMapper.toLegacyAddress(
                        address,
                        LegacyCountry.forMultipleAddresses(
                                address.getCountry(), normalizedPostcode)))
                // Legacy /multiple-addresses leaves out addresses with no premise.
                .filter(address -> address.premise() != null && !address.premise().isBlank())
                .toList();
    }

    public Optional<LegacyAddress> lookupLegacyAddressByPostcode(String postcode) {
        String normalizedPostcode = normalizePostcode(postcode);
        return findFirstByPostcode(postcode)
                .map(address -> legacyAddressMapper.toLegacyAddressWithoutPremise(
                        address,
                        LegacyCountry.forPostcode(address.getCountry(), normalizedPostcode)));
    }

    /**
     * Retries a lookup once when its database exception chain reports SQLSTATE 40001.
     *
     * @param postcode postcode to look up
     * @return matching address rows
     * @throws DataAccessException when the lookup fails or its single retry fails
     */
    private List<RoyalMailAddressLookup> findByPostcode(String postcode) {
        String normalizedPostcode = normalizePostcode(postcode);
        return retryOnceOnSerializationFailure(
                () -> royalMailAddressLookupRepository.findByNormalizedPostcode(
                        normalizedPostcode, excludeNotYetBuilt));
    }

    /** Looks up one stable first result and retries once on a serialization failure. */
    private Optional<RoyalMailAddressLookup> findFirstByPostcode(String postcode) {
        String normalizedPostcode = normalizePostcode(postcode);
        return retryOnceOnSerializationFailure(
                () -> royalMailAddressLookupRepository.findFirstByNormalizedPostcode(
                        normalizedPostcode, excludeNotYetBuilt));
    }

    private <T> T retryOnceOnSerializationFailure(Supplier<T> lookup) {
        try {
            return lookup.get();
        } catch (DataAccessException exception) {
            if (!hasSerializationFailure(exception)) {
                throw exception;
            }
            return lookup.get();
        }
    }

    private static String normalizePostcode(String postcode) {
        return postcode.toUpperCase(Locale.ROOT);
    }

    /**
     * Checks nested database causes for the PostgreSQL serialization-failure state.
     *
     * @param exception exception whose cause chain is inspected
     * @return true when the cause chain contains SQLSTATE 40001
     */
    private static boolean hasSerializationFailure(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException
                    && "40001".equals(sqlException.getSQLState())) {
                return true;
            }
        }
        return false;
    }
}
