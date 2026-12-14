package uk.gov.companieshouse.addresslookup.repository;

import java.util.List;
import java.util.Optional;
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
    @Query(value = RoyalMailAddressLookupSql.LOOKUP_SQL, nativeQuery = true)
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
    @Query(value = RoyalMailAddressLookupSql.LOOKUP_SQL + "LIMIT 1", nativeQuery = true)
    Optional<RoyalMailAddressLookup> findFirstByNormalizedPostcode(
            @Param("postcode") String postcode,
            @Param("excludeNotYetBuilt") boolean excludeNotYetBuilt);
}
