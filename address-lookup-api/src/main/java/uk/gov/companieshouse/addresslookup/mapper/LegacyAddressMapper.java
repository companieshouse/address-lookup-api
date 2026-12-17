package uk.gov.companieshouse.addresslookup.mapper;

import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.Named;
import uk.gov.companieshouse.addresslookup.entity.RoyalMailAddressLookup;
import uk.gov.companieshouse.addresslookup.model.LegacyAddress;

@Mapper(componentModel = "spring")
public interface LegacyAddressMapper {

    /**
     * Maps an address for /multiple-addresses.
     *
     * @param address address to map
     * @param country country resolved from the address and request postcode, see {@link LegacyCountry}
     * @return the legacy address with a premise
     */
    @Mapping(target = "premise", source = "address", qualifiedByName = "premise")
    @Mapping(target = "addressLine1", source = "address", qualifiedByName = "addressLine1")
    @Mapping(target = "addressLine2", source = "address", qualifiedByName = "addressLine2")
    @Mapping(target = "country", source = "country")
    LegacyAddress toLegacyAddress(RoyalMailAddressLookup address, String country);

    /**
     * Maps an address for /postcode.
     *
     * @param address address to map
     * @param country country resolved from the address and request postcode, see {@link LegacyCountry}
     * @return the legacy address without a premise
     */
    @Mapping(target = "premise", ignore = true)
    @Mapping(target = "addressLine1", source = "address", qualifiedByName = "streetOrLocality")
    @Mapping(target = "addressLine2", source = "address", qualifiedByName = "addressLine2")
    @Mapping(target = "country", source = "country")
    LegacyAddress toLegacyAddressWithoutPremise(RoyalMailAddressLookup address, String country);

    /** Builds the legacy premise using the rule table in {@link LegacyAddressLayout}. */
    @Named("premise")
    default String toPremise(RoyalMailAddressLookup address) {
        return LegacyAddressLayout.premise(address);
    }

    @Named("addressLine1")
    default String toAddressLine1(RoyalMailAddressLookup address) {
        return LegacyAddressLayout.addressLine1(address);
    }

    @Named("streetOrLocality")
    default String toStreetOrLocality(RoyalMailAddressLookup address) {
        return LegacyAddressLayout.streetOrLocality(address);
    }

    @Named("addressLine2")
    default String toAddressLine2(RoyalMailAddressLookup address) {
        return LegacyAddressLayout.addressLine2(address);
    }
}
