package uk.gov.companieshouse.addresslookup.repository;

import java.util.List;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import uk.gov.companieshouse.addresslookup.entity.RoyalMailAddressLookup;

public interface RoyalMailAddressLookupRepository
        extends
            Repository<RoyalMailAddressLookup, String> {

    /**
     * Finds ordered address lookup rows for the supplied normalized postcode.
     *
     * @param postcode postcode in uppercase without spaces
     * @param excludeNotYetBuilt whether Not Yet Built rows are excluded
     * @return matching address rows in the API's stable order
     */
    @Query(
            value = """
                    SELECT *
                    FROM address_lookup.address_lookup
                    WHERE upper(replace(postcode, ' ', '')) = :postcode
                      AND (
                          :excludeNotYetBuilt = false
                          OR description <> 'Not Yet Built'
                      )
                    ORDER BY buildingnumber, buildingname, organisationname, udprn, address_source
                    """,
            nativeQuery = true)
    List<RoyalMailAddressLookup> findByNormalizedPostcode(
            @Param("postcode") String postcode,
            @Param("excludeNotYetBuilt") boolean excludeNotYetBuilt);

    /**
     * Finds only the first ordered address for the supplied normalized postcode.
     *
     * @param postcode postcode in uppercase without spaces
     * @param excludeNotYetBuilt whether Not Yet Built rows are excluded
     * @return the first matching address, if any
     */
    @Query(
            value = """
                    SELECT *
                    FROM address_lookup.address_lookup
                    WHERE upper(replace(postcode, ' ', '')) = :postcode
                      AND (
                          :excludeNotYetBuilt = false
                          OR description <> 'Not Yet Built'
                      )
                    ORDER BY buildingnumber, buildingname, organisationname, udprn, address_source
                    LIMIT 1
                    """,
            nativeQuery = true)
    java.util.Optional<RoyalMailAddressLookup> findFirstByNormalizedPostcode(
            @Param("postcode") String postcode,
            @Param("excludeNotYetBuilt") boolean excludeNotYetBuilt);
}
