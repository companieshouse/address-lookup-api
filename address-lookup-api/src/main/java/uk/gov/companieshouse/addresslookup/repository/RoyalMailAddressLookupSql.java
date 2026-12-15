package uk.gov.companieshouse.addresslookup.repository;

/** Shared SQL keeps both lookup methods on the same filter and stable ordering. */
final class RoyalMailAddressLookupSql {

    static final String LOOKUP_SQL =
            """
                    SELECT *
                    FROM address_lookup.address_lookup
                    WHERE upper(replace(postcode, ' ', '')) = :postcode
                      AND (
                          :excludeNotYetBuilt = false
                          OR description <> 'Not Yet Built'
                      )
                    ORDER BY buildingnumber, buildingname, organisationname, udprn, address_source
                    """;

    private RoyalMailAddressLookupSql() {}
}
