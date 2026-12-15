package uk.gov.companieshouse.addresslookup.mapper;

import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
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
    @Mapping(target = "premise", expression = "java(toPremise(address))")
    @Mapping(target = "addressLine1", expression = "java(toAddressLine1(address))")
    @Mapping(target = "addressLine2", expression = "java(toAddressLine2(address))")
    @Mapping(target = "country", source = "country")
    LegacyAddress toLegacyAddress(RoyalMailAddressLookup address, String country);

    /**
     * Maps an address for /postcode.
     *
     * @param address address to map
     * @param country country resolved from the address and request postcode, see {@link LegacyCountry}
     * @return the legacy address without a premise
     */
    @Mapping(target = "premise", expression = "java((String) null)")
    @Mapping(target = "addressLine1", expression = "java(toStreetOrLocality(address))")
    @Mapping(target = "addressLine2", expression = "java(toAddressLine2(address))")
    @Mapping(target = "country", source = "country")
    LegacyAddress toLegacyAddressWithoutPremise(RoyalMailAddressLookup address, String country);

    /**
     * Builds the legacy premise using the rule table in {@link LegacyAddressLayout}.
     *
     * @param address address with the premise components
     * @return nonblank components joined by a space, or an empty string
     */
    default String toPremise(RoyalMailAddressLookup address) {
        return LegacyAddressLayout.premise(address);
    }

    default String toAddressLine1(RoyalMailAddressLookup address) {
        return LegacyAddressLayout.addressLine1(address);
    }

    default String toStreetOrLocality(RoyalMailAddressLookup address) {
        return LegacyAddressLayout.streetOrLocality(address);
    }

    default String toAddressLine2(RoyalMailAddressLookup address) {
        return LegacyAddressLayout.addressLine2(address);
    }

    default String join(String... parts) {
        String value =
                Stream.of(parts)
                        .filter(Objects::nonNull)
                        .map(String::trim)
                        .filter(part -> !part.isBlank())
                        .collect(Collectors.joining(" "));

        return value.isBlank() ? "" : value;
    }
}
