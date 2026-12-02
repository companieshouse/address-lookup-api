-- Jira: ALS-188
-- Purpose: Enable PostGIS, install aws_s3 where available, and create the database-feed schemas.
-- Author/team: Address Lookup Service
-- Date: 2026-12-01
CREATE EXTENSION IF NOT EXISTS postgis;

-- os_ingest.read_landing_json reads Landing with aws_s3. On Aurora the extension is installed here
-- when the migration role is allowed to; elsewhere (local Postgres) it is skipped. The Aurora
-- cluster also needs an s3Import IAM role and KMS decrypt on the Landing bucket (see database/README.md).
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_available_extensions WHERE name = 'aws_s3') THEN
        CREATE EXTENSION IF NOT EXISTS aws_s3 CASCADE;
    ELSE
        RAISE NOTICE 'aws_s3 extension is not available; read_landing_json needs it to read Landing';
    END IF;
EXCEPTION WHEN insufficient_privilege THEN
    RAISE WARNING 'Not allowed to create aws_s3; ask a DBA to run CREATE EXTENSION aws_s3 CASCADE';
END
$$;

CREATE SCHEMA os_control;
CREATE SCHEMA os_stage;
CREATE SCHEMA os_data;
CREATE SCHEMA os_ingest;
CREATE SCHEMA address_lookup;
