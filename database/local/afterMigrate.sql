-- Jira: ALS-188
-- Purpose: Build the active table primary keys and indexes after the local seed data is loaded.
-- Author/team: Address Lookup Service
-- Date: 2026-12-01
-- Local only: this directory is not on the production Flyway locations. The versioned migrations
-- create the active tables without keys or indexes; this callback runs after the local seeds,
-- including any R__seed_*.sql, so a seed with a duplicate key fails start-up.
CALL os_control.create_active_indexes();
