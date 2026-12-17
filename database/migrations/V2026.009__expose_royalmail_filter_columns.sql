-- Jira: ALS-179
-- Purpose: Expose the Royal Mail description used for API response filtering.
-- Author/team: Address Lookup Service
-- Date: 2026-12-10
CREATE OR REPLACE VIEW address_lookup.address_lookup AS
SELECT
    'GB-' || gb.udprn::text AS id,
    'GB'::text AS address_source,
    gb.udprn,
    gb.organisationname,
    gb.departmentname,
    gb.subbuildingname,
    gb.buildingname,
    gb.buildingnumber,
    gb.dependentthoroughfare,
    gb.thoroughfare,
    gb.doubledependentlocality,
    gb.dependentlocality,
    gb.posttown,
    gb.postcode,
    gb.postcodetype,
    gb.deliverypointsuffix,
    gb.uprn,
    gb.latitude,
    gb.longitude,
    gb.country,
    gb.description
FROM os_data.add_gb_royalmailaddress_v2 gb
UNION ALL
SELECT
    'ISL-' || isl.udprn::text AS id,
    'ISL'::text AS address_source,
    isl.udprn,
    isl.organisationname,
    isl.departmentname,
    isl.subbuildingname,
    isl.buildingname,
    isl.buildingnumber,
    isl.dependentthoroughfare,
    isl.thoroughfare,
    isl.doubledependentlocality,
    isl.dependentlocality,
    isl.posttown,
    isl.postcode,
    isl.postcodetype,
    isl.deliverypointsuffix,
    isl.uprn,
    isl.latitude,
    isl.longitude,
    isl.country,
    isl.description
FROM os_data.add_isl_royalmailaddress_v2 isl;
