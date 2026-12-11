-- Jira: ALS-195
-- Purpose: Replace the FULL load procedures with one-unit-at-a-time procedures for the db-migrate Lambda.
-- Author/team: Address Lookup Service
-- Date: 2026-12-08
-- import_version and build_indexes each ran for longer than one Lambda run. The db-migrate Lambda now
-- runs the FULL load as units of work, one per invocation, each in one transaction that the caller
-- commits or rolls back. Every procedure takes the transaction-level advisory lock
-- os_ingest.release_lock_key(), so a COU apply can never overlap a unit, and none of them commits
-- itself. The Lambda works out which unit is next from the database (the manifest row, the ledger,
-- pg_indexes and release_history), so a lost or repeated invocation is harmless.
--
-- A failed unit raises an exception, which rolls the unit back. Two failures carry their own SQLSTATE
-- so the Lambda can tell them from an unexpected error:
--   AL001  the release is not complete (the completeness check failed)
--   AL002  another FULL load unit or a COU apply holds the release lock
--   AL003  the release is rejected: its manifest fails a check, it is not newer than the active
--          data, or later releases build on it
-- Only the FULL version the operator names is loaded. The Lambda builds the Landing keys itself.

DROP PROCEDURE os_ingest.import_version(text, text, text, text, text, text);
DROP PROCEDURE os_ingest.build_indexes(text);

COMMENT ON FUNCTION os_ingest.release_lock_key() IS
    'Advisory lock key held (pg_advisory_xact_lock) by each FULL load unit and by the Upload COU apply, so none of them can overlap.';

-- Unit 1. Checks the manifest, records the manifest row and clears the ledger.
-- The manifest is the data_package_manifest.json that the Lambda has already checked is tagged
-- NO_THREATS_FOUND, because aws_s3 cannot read object tags.
CREATE PROCEDURE os_ingest.full_prepare(
    p_data_package text,
    p_version_id text,
    p_bucket text,
    p_region text,
    p_manifest_key text
)
LANGUAGE plpgsql
AS $$
DECLARE
    v_manifest jsonb;
    v_release_id text;
    v_dataset text;
    v_table text;
    v_contract_version text;
    v_srid integer;
    v_crs text;
    v_latest_target date;
BEGIN
    IF NOT pg_try_advisory_xact_lock(os_ingest.release_lock_key()) THEN
        RAISE EXCEPTION 'Another FULL load unit or COU apply holds the release lock' USING ERRCODE = 'AL002';
    END IF;

    v_manifest := os_ingest.read_landing_json(p_bucket, p_manifest_key, p_region);
    v_release_id := v_manifest ->> 'releaseId';

    IF v_release_id IS NULL OR v_manifest ->> 'mode' IS DISTINCT FROM 'FULL' THEN
        RAISE EXCEPTION 'Manifest is not a FULL release manifest' USING ERRCODE = 'AL003';
    END IF;
    IF v_manifest ->> 'dataPackageId' IS DISTINCT FROM p_data_package
        OR v_manifest ->> 'versionId' IS DISTINCT FROM p_version_id THEN
        RAISE EXCEPTION 'Manifest is for data package % version %, not % version %',
            v_manifest ->> 'dataPackageId', v_manifest ->> 'versionId',
            p_data_package, p_version_id USING ERRCODE = 'AL003';
    END IF;
    FOR v_dataset, v_contract_version, v_table IN
        SELECT dataset, version, active_table FROM os_control.schema_contract
        WHERE enabled ORDER BY dataset
    LOOP
        IF v_manifest -> v_dataset -> 'summary' -> 'recordCount' IS NULL THEN
            RAISE EXCEPTION 'Manifest has no recordCount for dataset %', v_dataset USING ERRCODE = 'AL003';
        END IF;
        IF v_manifest -> v_dataset -> 'summary' ->> 'schemaVersion' IS DISTINCT FROM v_contract_version THEN
            RAISE EXCEPTION 'Dataset % has schemaVersion %, the contract is %', v_dataset,
                v_manifest -> v_dataset -> 'summary' ->> 'schemaVersion', v_contract_version
                USING ERRCODE = 'AL003';
        END IF;
        SELECT g.srid INTO v_srid FROM public.geometry_columns g
        WHERE g.f_table_schema = 'os_data' AND g.f_table_name = v_table
            AND g.f_geometry_column = 'geometry';
        v_crs := v_manifest -> v_dataset -> 'summary' ->> 'crs';
        IF v_crs IS NULL OR substring(v_crs FROM '(\d+)$') IS DISTINCT FROM v_srid::text THEN
            RAISE EXCEPTION 'Dataset % has crs %, the active table uses EPSG:%', v_dataset, v_crs, v_srid
                USING ERRCODE = 'AL003';
        END IF;
    END LOOP;

    IF EXISTS (SELECT 1 FROM os_data.release_history WHERE release_id = v_release_id) THEN
        IF EXISTS (SELECT 1 FROM os_data.release_history WHERE previous = v_release_id) THEN
            RAISE EXCEPTION 'Release % cannot be re-imported: later releases build on it', v_release_id
                USING ERRCODE = 'AL003';
        END IF;
        -- The tables are about to be replaced, so the release is no longer active until
        -- full_record_release records it again.
        DELETE FROM os_data.release_history WHERE release_id = v_release_id;
    END IF;
    SELECT max(h.target::date) INTO v_latest_target FROM os_data.release_history h;
    -- A FULL that is prepared but not yet recorded also counts: a delayed retry of an older release
    -- must not wipe the newer one that has superseded it. An equal target blocks too: two packages
    -- for the same drop cannot be ordered by date, so preparing over one is an explicit decision.
    -- Re-preparing this same release stays allowed; its own manifest and history rows do not count.
    SELECT greatest(v_latest_target, max(m.target::date)) INTO v_latest_target
    FROM os_stage.data_package_manifest m
    WHERE m.mode = 'FULL' AND m.release_id <> v_release_id;
    IF v_latest_target IS NOT NULL AND (v_manifest ->> 'target')::date <= v_latest_target THEN
        RAISE EXCEPTION 'Release % targets %, not newer than the active data (%)',
            v_release_id, v_manifest ->> 'target', v_latest_target USING ERRCODE = 'AL003';
    END IF;

    -- The tables are about to be replaced, so no ledger row of any release describes them any more.
    -- Every other FULL preparation is superseded too: without its manifest row the import, check and
    -- index units reject it as not prepared, so a delayed retry cannot touch this release's tables.
    DELETE FROM os_stage.import_ledger;
    DELETE FROM os_stage.data_package_manifest WHERE mode = 'FULL';
    INSERT INTO os_stage.data_package_manifest (
        release_id, mode, target, previous, package_id, version_id, datasets
    )
    SELECT
        v_release_id, 'FULL', v_manifest ->> 'target', NULL, p_data_package, p_version_id,
        jsonb_agg(
            jsonb_build_object(
                'dataset', c.dataset,
                'file', c.dataset || '.csv',
                'rows', (v_manifest -> c.dataset -> 'summary' ->> 'recordCount')::bigint
            ) ORDER BY c.dataset)
    FROM os_control.schema_contract c
    WHERE c.enabled;
END
$$;

COMMENT ON PROCEDURE os_ingest.full_prepare(text, text, text, text, text) IS
    'FULL load unit: checks the manifest, records the manifest row and clears the import ledger.';

-- Unit 2 (once per dataset). Drops the keys and indexes of the dataset's table, truncates it, loads
-- the main CSV, builds the geometry and inserts the ledger row. Re-running reloads that dataset only.
-- The CSV geometry is loaded as text and replaced by build_full_geometry, so it is never parsed.
CREATE PROCEDURE os_ingest.full_import_dataset(
    p_release_id text,
    p_dataset text,
    p_bucket text,
    p_region text,
    p_csv_key text
)
LANGUAGE plpgsql
AS $$
DECLARE
    v_table text;
    v_srid integer;
    v_file text;
    v_columns text;
    v_rows bigint;
    v_def record;
BEGIN
    IF NOT pg_try_advisory_xact_lock(os_ingest.release_lock_key()) THEN
        RAISE EXCEPTION 'Another FULL load unit or COU apply holds the release lock' USING ERRCODE = 'AL002';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM os_stage.data_package_manifest WHERE release_id = p_release_id AND mode = 'FULL'
    ) THEN
        RAISE EXCEPTION 'Release % has not been prepared', p_release_id;
    END IF;
    SELECT active_table INTO v_table FROM os_control.schema_contract
    WHERE dataset = p_dataset AND enabled;
    IF v_table IS NULL THEN
        RAISE EXCEPTION 'Unknown dataset %', p_dataset;
    END IF;
    IF EXISTS (SELECT 1 FROM os_data.release_history WHERE previous = p_release_id) THEN
        RAISE EXCEPTION 'Release % cannot be re-imported: later releases build on it', p_release_id
            USING ERRCODE = 'AL003';
    END IF;
    -- The table is about to be replaced, so the release is no longer active until
    -- full_record_release records it again.
    DELETE FROM os_data.release_history WHERE release_id = p_release_id;

    v_file := p_dataset || '.csv';
    SELECT g.srid INTO v_srid FROM public.geometry_columns g
    WHERE g.f_table_schema = 'os_data' AND g.f_table_name = v_table
        AND g.f_geometry_column = 'geometry';

    FOR v_def IN
        SELECT d.table_name, d.index_name, d.index_type
        FROM os_control.index_definition d
        WHERE d.dataset = p_dataset
    LOOP
        IF v_def.index_type = 'primary_key' THEN
            EXECUTE format('ALTER TABLE %s DROP CONSTRAINT IF EXISTS %I',
                v_def.table_name, v_def.index_name);
        ELSE
            EXECUTE format('DROP INDEX IF EXISTS os_data.%I', v_def.index_name);
        END IF;
    END LOOP;
    EXECUTE format('TRUNCATE os_data.%I', v_table);
    EXECUTE format('ALTER TABLE os_data.%I ALTER COLUMN release_id SET DEFAULT %L',
        v_table, p_release_id);
    EXECUTE format('ALTER TABLE os_data.%I ALTER COLUMN geometry TYPE text', v_table);

    SELECT string_agg(quote_ident(attname), ',' ORDER BY attnum) INTO v_columns
    FROM pg_attribute
    WHERE attrelid = format('os_data.%I', v_table)::regclass
        AND attnum > 0 AND NOT attisdropped AND attname <> 'release_id';

    PERFORM aws_s3.table_import_from_s3(
        format('os_data.%I', v_table), v_columns,
        '(format csv, header match, encoding ''UTF8'')',
        p_bucket, p_csv_key, p_region);
    -- release_id only exists to fill the column during the load; a default left on the table
    -- would silently stamp rows written later with this release.
    EXECUTE format('ALTER TABLE os_data.%I ALTER COLUMN release_id DROP DEFAULT', v_table);
    PERFORM os_ingest.build_full_geometry(format('os_data.%I', v_table)::regclass, v_srid);

    EXECUTE format('SELECT count(*) FROM os_data.%I', v_table) INTO v_rows;
    DELETE FROM os_stage.import_ledger WHERE release_id = p_release_id AND dataset = p_dataset;
    INSERT INTO os_stage.import_ledger (release_id, dataset, file, rows)
    VALUES (p_release_id, p_dataset, v_file, v_rows);
    RAISE NOTICE 'Imported % rows into os_data.%', v_rows, v_table;
END
$$;

COMMENT ON PROCEDURE os_ingest.full_import_dataset(text, text, text, text, text) IS
    'FULL load unit: replaces one active table with the dataset''s main CSV from Landing and records the ledger row.';

-- Unit 3. The completeness check: every manifest file is in the ledger with the expected rows.
CREATE PROCEDURE os_ingest.full_check(p_release_id text)
LANGUAGE plpgsql
AS $$
DECLARE
    v_problems text;
BEGIN
    IF NOT pg_try_advisory_xact_lock(os_ingest.release_lock_key()) THEN
        RAISE EXCEPTION 'Another FULL load unit or COU apply holds the release lock' USING ERRCODE = 'AL002';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM os_stage.data_package_manifest WHERE release_id = p_release_id AND mode = 'FULL'
    ) THEN
        RAISE EXCEPTION 'Release % has not been prepared', p_release_id;
    END IF;
    IF NOT os_ingest.is_release_complete(p_release_id) THEN
        SELECT string_agg(
            format('%s/%s: %s (expected %s, loaded %s)',
                c.dataset, c.file, c.status, c.expected_rows, c.loaded_rows), '; ')
        INTO v_problems
        FROM os_ingest.check_release_completeness(p_release_id) c
        WHERE c.status <> 'OK';
        RAISE EXCEPTION 'Completeness check failed for release %: %', p_release_id, v_problems
            USING ERRCODE = 'AL001';
    END IF;
END
$$;

COMMENT ON PROCEDURE os_ingest.full_check(text) IS
    'FULL load unit: fails with SQLSTATE AL001 unless the release was imported completely.';

-- Unit 4 (once per os_control.index_definition entry). Creates one primary key or index if it does
-- not exist yet. A duplicate key value fails the unit with unique_violation (23505).
CREATE PROCEDURE os_ingest.full_build_index(p_release_id text, p_index_name text)
LANGUAGE plpgsql
SET maintenance_work_mem = '1GB'
AS $$
DECLARE
    r os_control.index_definition%ROWTYPE;
BEGIN
    IF NOT pg_try_advisory_xact_lock(os_ingest.release_lock_key()) THEN
        RAISE EXCEPTION 'Another FULL load unit or COU apply holds the release lock' USING ERRCODE = 'AL002';
    END IF;
    IF NOT os_ingest.is_release_complete(p_release_id) THEN
        RAISE EXCEPTION 'Release % has not been imported completely', p_release_id USING ERRCODE = 'AL001';
    END IF;
    SELECT * INTO r FROM os_control.index_definition WHERE index_name = p_index_name;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Unknown index %', p_index_name;
    END IF;

    IF r.index_type = 'primary_key' THEN
        IF NOT EXISTS (
            SELECT 1 FROM pg_constraint
            WHERE conrelid = r.table_name::regclass AND conname = r.index_name
        ) THEN
            EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I PRIMARY KEY (%s)',
                r.table_name, r.index_name, r.definition);
        END IF;
    ELSE
        EXECUTE format('CREATE INDEX IF NOT EXISTS %I ON %s (%s)',
            r.index_name, r.table_name, r.definition);
    END IF;
END
$$;

COMMENT ON PROCEDURE os_ingest.full_build_index(text, text) IS
    'FULL load unit: creates one os_control.index_definition entry on its active table if it does not exist yet.';

-- Unit 5. Runs the row-count checks, analyses the six active tables and records the release in
-- release_history as a new chain (previous is NULL) with the row count of each active table, which
-- the drift check compares with the Ordnance Survey metadata. Fails unless the release was imported
-- completely and each active table still holds exactly the ledger's rows. Re-running refreshes the
-- history row.
CREATE PROCEDURE os_ingest.full_record_release(p_release_id text)
LANGUAGE plpgsql
AS $$
DECLARE
    v_manifest os_stage.data_package_manifest%ROWTYPE;
    v_dataset text;
    v_table text;
    v_expected bigint;
    v_actual bigint;
    v_row_counts jsonb := '{}'::jsonb;
BEGIN
    IF NOT pg_try_advisory_xact_lock(os_ingest.release_lock_key()) THEN
        RAISE EXCEPTION 'Another FULL load unit or COU apply holds the release lock' USING ERRCODE = 'AL002';
    END IF;

    SELECT * INTO v_manifest
    FROM os_stage.data_package_manifest WHERE release_id = p_release_id;
    IF NOT FOUND OR v_manifest.mode <> 'FULL' THEN
        RAISE EXCEPTION 'Release % is not an imported FULL release', p_release_id;
    END IF;
    IF NOT os_ingest.is_release_complete(p_release_id) THEN
        RAISE EXCEPTION 'Release % has not been imported completely', p_release_id USING ERRCODE = 'AL001';
    END IF;

    FOR v_dataset, v_table IN
        SELECT dataset, active_table FROM os_control.schema_contract
        WHERE enabled ORDER BY dataset
    LOOP
        EXECUTE format('SELECT count(*) FROM os_data.%I', v_table) INTO v_actual;
        SELECT l.rows INTO v_expected FROM os_stage.import_ledger l
        WHERE l.release_id = p_release_id AND l.dataset = v_dataset;
        IF v_actual IS DISTINCT FROM v_expected THEN
            RAISE EXCEPTION 'Active table os_data.% holds % rows, release % loaded %',
                v_table, v_actual, p_release_id, v_expected;
        END IF;
        v_row_counts := v_row_counts || jsonb_build_object(v_dataset, v_actual);
    END LOOP;

    FOR v_table IN
        SELECT active_table FROM os_control.schema_contract WHERE enabled ORDER BY dataset
    LOOP
        EXECUTE format('SELECT count(*) FROM os_data.%I WHERE release_id <> %L', v_table, p_release_id)
            INTO v_actual;
        IF v_actual > 0 THEN
            RAISE EXCEPTION 'Active table os_data.% holds % rows from another release',
                v_table, v_actual;
        END IF;
        EXECUTE format('ANALYZE os_data.%I', v_table);
    END LOOP;

    INSERT INTO os_data.release_history (release_id, previous, mode, target, row_counts)
    VALUES (p_release_id, NULL, 'FULL', v_manifest.target, v_row_counts)
    ON CONFLICT (release_id) DO UPDATE
        SET target = EXCLUDED.target, row_counts = EXCLUDED.row_counts, applied_at = now();
END
$$;

COMMENT ON PROCEDURE os_ingest.full_record_release(text) IS
    'FULL load unit: checks the row counts, analyses the active tables and records the release as a new chain in release_history.';
