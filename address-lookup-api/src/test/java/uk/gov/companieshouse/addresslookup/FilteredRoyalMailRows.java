package uk.gov.companieshouse.addresslookup;

import org.springframework.jdbc.core.JdbcTemplate;

final class FilteredRoyalMailRows {

    static final String POSTCODE = "ZZ99 9ZZ";

    private FilteredRoyalMailRows() {}

    static void insertInto(JdbcTemplate jdbcTemplate) {
        insert(
                jdbcTemplate,
                900000001,
                "Not Yet Built",
                "Built Address",
                "1 NOT YET BUILT",
                "NUB ROAD",
                1);
        insert(
                jdbcTemplate,
                900000002,
                "Postcode Address File",
                "Prebuild Address",
                "2 PREBUILD",
                "PREBUILD ROAD",
                2);
        insert(
                jdbcTemplate,
                900000003,
                "Not Yet Built",
                "Prebuild Address",
                "3 BOTH FLAGS",
                "BOTH ROAD",
                3);
        insert(
                jdbcTemplate,
                900000004,
                "Postcode Address File",
                "Built Address",
                "4 BUILT",
                "BUILT ROAD",
                4);
    }

    private static void insert(
            JdbcTemplate jdbcTemplate,
            int udprn,
            String description,
            String matchedAddressFeatureType,
            String buildingName,
            String thoroughfare,
            int buildingNumber) {
        jdbcTemplate.update(
                """
                INSERT INTO os_data.add_gb_royalmailaddress_v2 (
                    udprn, versiondate, versionavailablefromdate, changetype, theme, description,
                    buildingname, buildingnumber, thoroughfare, posttown, postcode, postcodetype,
                    postcodearea, postcodedistrict, postcodesector, fulladdress, country,
                    deliverypointsuffix, updatedate, entrydate, easting, northing, latitude,
                    longitude, geometry, positionalaccuracy, geometryallocationmethod, matchtype,
                    matchedaddressfeaturetype, release_id
                ) VALUES (
                    ?, DATE '2026-10-01', TIMESTAMP '2026-10-01 00:00:00', 'New', 'Address', ?,
                    ?, ?, ?, 'TEST TOWN', ?, 'Small User', 'ZZ', 'ZZ99', 'ZZ99 9',
                    ?, 'England', '1A', DATE '2026-10-01', DATE '2026-10-01', 0, 0, 51.0, -1.0,
                    ST_SetSRID(ST_MakePoint(0, 0), 27700), 'Central Internal Position',
                    'Matched UPRN', 'Direct', ?, 'als-179-test'
                )
                """,
                udprn,
                description,
                buildingName,
                buildingNumber,
                thoroughfare,
                POSTCODE,
                buildingName
                        + ", "
                        + buildingNumber
                        + " "
                        + thoroughfare
                        + ", TEST TOWN, "
                        + POSTCODE,
                matchedAddressFeatureType);
    }
}
