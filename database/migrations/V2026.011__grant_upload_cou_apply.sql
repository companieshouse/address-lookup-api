-- Jira: ALS-155
-- Purpose: Grant the Upload Lambda's COU apply permissions on the six active tables.
-- Author/team: Address Lookup Service
-- Date: 2026-12-16
-- Guarded on the role existing, like V2026.006: db-bootstrap creates als_upload outside Flyway.
-- The grants cover exactly what CouApplier and its preconditions touch: delete/upsert on the six
-- active tables, append to release_history, read the dataset contract for the PK precondition,
-- and take the release advisory lock. No TRUNCATE, no DDL, no procedures beyond those already
-- granted in V2026.006.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'als_upload') THEN
        RAISE NOTICE 'Role als_upload does not exist; skipping Upload COU apply grants';
        RETURN;
    END IF;
    GRANT USAGE ON SCHEMA os_data TO als_upload;
    GRANT SELECT, INSERT, UPDATE, DELETE ON os_data.add_gb_royalmailaddress_v2,
        os_data.add_isl_royalmailaddress_v2,
        os_data.add_gb_builtaddress,
        os_data.add_isl_builtaddress,
        os_data.add_gb_prebuildaddress,
        os_data.add_isl_prebuildaddress TO als_upload;
    GRANT SELECT, INSERT ON os_data.release_history TO als_upload;
    GRANT USAGE ON SCHEMA os_control TO als_upload;
    GRANT SELECT ON os_control.schema_contract TO als_upload;
END
$$;