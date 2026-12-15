-- Jira: ALS-189
-- Purpose: Add the manual FULL load procedures, which load straight into the active os_data tables.
-- Author/team: Address Lookup Service
-- Date: 2026-12-04
-- A FULL only runs when nothing is live (the API is not serving from the active tables and COU is
-- stopped), so there are no FULL staging tables, no promotion swap and no retained previous tables.
-- The Supply Pipeline calls these procedures; Flyway installs them but never runs them.
-- Both procedures can be re-run safely.

COMMENT ON FUNCTION os_ingest.release_lock_key() IS
    'Advisory lock key held by the FULL load (session level for import_version, transaction level for'
    ' build_indexes) and by the Upload COU apply, so none of them can overlap.';

-- Imports the six main dataset CSVs of one FULL release from Landing into the active tables.
-- The caller passes the Landing keys the pipeline wrote: the manifest key
-- landing/<feed>/<package>/<version>/manifest/data_package_manifest.json and the CSV prefix
-- landing/<feed>/<package>/<version>/downloads/ (the feed is initial_full or monthly_full).
-- The Supply Pipeline has already checked that every CSV and the manifest are tagged
-- NO_THREATS_FOUND, because aws_s3 cannot read object tags. Only <dataset>.csv is read; the
-- extract-only sub-table CSVs are ignored.
--
-- Holds the session-level advisory lock os_ingest.release_lock_key() for the whole call, so no COU
-- apply can overlap it. A session-level lock survives the COMMIT after each dataset, which a
-- transaction-level lock would not. The call fails at once when the lock is already held. A failure
-- after the lock is taken (for example a COPY error) cannot release it here, because a procedure
-- that commits cannot have an exception handler: end the session, or run
-- SELECT pg_advisory_unlock(os_ingest.release_lock_key()), before the next call from the same
-- session.
--
-- For each dataset one transaction drops the primary key and indexes left by a previous FULL (none
-- on the first), truncates the table, loads the CSV with the release_id, builds the geometry and
-- inserts the ledger row. The CSV geometry is loaded as text and replaced by build_full_geometry,
-- so it is never parsed. A re-run reloads every dataset, so it also replaces a release that
-- build_indexes has already recorded, as long as no later release builds on it. The manifest row
-- is inserted first because the ledger references it. The procedure ends with the completeness
-- check, and build_indexes then recreates the keys and indexes.
-- No COMMIT is allowed with a SET clause on the procedure, so lock_timeout is not set; the
-- advisory lock is taken with pg_try_advisory_lock instead of waiting.
CREATE PROCEDURE os_ingest.import_version(
    p_data_package text,
    p_version_id text,
    p_bucket text,
    p_region text,
    p_manifest_key text,
    p_csv_prefix text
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
    v_file text;
    v_columns text;
    v_rows bigint;
    v_problems text;
    v_latest_target date;
    v_def record;
BEGIN
    v_manifest := os_ingest.read_landing_json(p_bucket, p_manifest_key, p_region);
    v_release_id := v_manifest ->> 'releaseId';

    IF v_release_id IS NULL OR v_manifest ->> 'mode' IS DISTINCT FROM 'FULL' THEN
        RAISE EXCEPTION 'Manifest is not a FULL release manifest';
    END IF;
    IF v_manifest ->> 'dataPackageId' IS DISTINCT FROM p_data_package
        OR v_manifest ->> 'versionId' IS DISTINCT FROM p_version_id THEN
        RAISE EXCEPTION 'Manifest is for data package % version %, not % version %',
            v_manifest ->> 'dataPackageId', v_manifest ->> 'versionId',
            p_data_package, p_version_id;
    END IF;
    FOR v_dataset, v_contract_version, v_table IN
        SELECT dataset, version, active_table FROM os_control.schema_contract
        WHERE enabled ORDER BY dataset
    LOOP
        IF v_manifest -> v_dataset -> 'summary' -> 'recordCount' IS NULL THEN
            RAISE EXCEPTION 'Manifest has no recordCount for dataset %', v_dataset;
        END IF;
        IF v_manifest -> v_dataset -> 'summary' ->> 'schemaVersion' IS DISTINCT FROM v_contract_version THEN
            RAISE EXCEPTION 'Dataset % has schemaVersion %, the contract is %', v_dataset,
                v_manifest -> v_dataset -> 'summary' ->> 'schemaVersion', v_contract_version;
        END IF;
        SELECT g.srid INTO v_srid FROM public.geometry_columns g
        WHERE g.f_table_schema = 'os_data' AND g.f_table_name = v_table
            AND g.f_geometry_column = 'geometry';
        v_crs := v_manifest -> v_dataset -> 'summary' ->> 'crs';
        IF v_crs IS NULL OR substring(v_crs FROM '(\d+)$') IS DISTINCT FROM v_srid::text THEN
            RAISE EXCEPTION 'Dataset % has crs %, the active table uses EPSG:%', v_dataset, v_crs, v_srid;
        END IF;
    END LOOP;

    IF NOT pg_try_advisory_lock(os_ingest.release_lock_key()) THEN
        RAISE EXCEPTION 'Another FULL load or COU apply holds the release lock';
    END IF;

    IF EXISTS (SELECT 1 FROM os_data.release_history WHERE release_id = v_release_id) THEN
        IF EXISTS (SELECT 1 FROM os_data.release_history WHERE previous = v_release_id) THEN
            PERFORM pg_advisory_unlock(os_ingest.release_lock_key());
            RAISE EXCEPTION 'Release % cannot be re-imported: later releases build on it', v_release_id;
        END IF;
        -- The tables are about to be replaced, so the release is no longer active until
        -- build_indexes records it again.
        DELETE FROM os_data.release_history WHERE release_id = v_release_id;
    END IF;
    SELECT max(h.target::date) INTO v_latest_target FROM os_data.release_history h;
    IF v_latest_target IS NOT NULL AND (v_manifest ->> 'target')::date < v_latest_target THEN
        PERFORM pg_advisory_unlock(os_ingest.release_lock_key());
        RAISE EXCEPTION 'Release % targets %, older than the active data (%)',
            v_release_id, v_manifest ->> 'target', v_latest_target;
    END IF;

    -- The tables are about to be replaced, so no ledger row of any release describes them any more.
    -- This stops build_indexes recording an earlier release over this release's data.
    DELETE FROM os_stage.import_ledger;
    DELETE FROM os_stage.data_package_manifest WHERE release_id = v_release_id;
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
    COMMIT;

    FOR v_dataset, v_table IN
        SELECT dataset, active_table FROM os_control.schema_contract
        WHERE enabled ORDER BY dataset
    LOOP
        v_file := v_dataset || '.csv';
        SELECT g.srid INTO v_srid FROM public.geometry_columns g
        WHERE g.f_table_schema = 'os_data' AND g.f_table_name = v_table
            AND g.f_geometry_column = 'geometry';

        FOR v_def IN
            SELECT d.table_name, d.index_name, d.index_type
            FROM os_control.index_definition d
            WHERE d.dataset = v_dataset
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
            v_table, v_release_id);
        EXECUTE format('ALTER TABLE os_data.%I ALTER COLUMN geometry TYPE text', v_table);

        SELECT string_agg(quote_ident(attname), ',' ORDER BY attnum) INTO v_columns
        FROM pg_attribute
        WHERE attrelid = format('os_data.%I', v_table)::regclass
            AND attnum > 0 AND NOT attisdropped AND attname <> 'release_id';

        PERFORM aws_s3.table_import_from_s3(
            format('os_data.%I', v_table), v_columns,
            '(format csv, header match, encoding ''UTF8'')',
            p_bucket, p_csv_prefix || v_file, p_region);
        -- release_id only exists to fill the column during the load; a default left on the table
        -- would silently stamp rows written later with this release.
        EXECUTE format('ALTER TABLE os_data.%I ALTER COLUMN release_id DROP DEFAULT', v_table);
        PERFORM os_ingest.build_full_geometry(format('os_data.%I', v_table)::regclass, v_srid);

        EXECUTE format('SELECT count(*) FROM os_data.%I', v_table) INTO v_rows;
        INSERT INTO os_stage.import_ledger (release_id, dataset, file, rows)
        VALUES (v_release_id, v_dataset, v_file, v_rows);
        RAISE NOTICE 'Imported % rows into os_data.%', v_rows, v_table;
        COMMIT;
    END LOOP;

    IF NOT os_ingest.is_release_complete(v_release_id) THEN
        SELECT string_agg(
            format('%s/%s: %s (expected %s, loaded %s)',
                c.dataset, c.file, c.status, c.expected_rows, c.loaded_rows), '; ')
        INTO v_problems
        FROM os_ingest.check_release_completeness(v_release_id) c
        WHERE c.status <> 'OK';
        PERFORM pg_advisory_unlock(os_ingest.release_lock_key());
        RAISE EXCEPTION 'Completeness check failed for release %: %', v_release_id, v_problems;
    END IF;

    PERFORM pg_advisory_unlock(os_ingest.release_lock_key());
END
$$;

COMMENT ON PROCEDURE os_ingest.import_version(text, text, text, text, text, text) IS
    'Loads the six FULL dataset CSVs from Landing straight into the active tables, one transaction per dataset, under the session-level release lock.';

-- Creates the primary keys and indexes on the six active tables, analyses them and records the
-- release in release_history as a new chain (previous is NULL) with the row count of each active
-- table, which the drift check compares with the Ordnance Survey metadata. Fails unless the
-- release was imported completely and each active table still holds exactly the ledger's rows. A
-- duplicate key value fails the call and leaves nothing recorded. Re-running refreshes the
-- history row.
CREATE PROCEDURE os_ingest.build_indexes(p_release_id text)
LANGUAGE plpgsql
SET maintenance_work_mem = '1GB'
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
        RAISE EXCEPTION 'Another FULL load or COU apply holds the release lock';
    END IF;

    SELECT * INTO v_manifest
    FROM os_stage.data_package_manifest WHERE release_id = p_release_id;
    IF NOT FOUND OR v_manifest.mode <> 'FULL' THEN
        RAISE EXCEPTION 'Release % is not an imported FULL release', p_release_id;
    END IF;
    IF NOT os_ingest.is_release_complete(p_release_id) THEN
        RAISE EXCEPTION 'Release % has not been imported completely', p_release_id;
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
    END LOOP;

    CALL os_control.create_active_indexes();

    INSERT INTO os_data.release_history (release_id, previous, mode, target, row_counts)
    VALUES (p_release_id, NULL, 'FULL', v_manifest.target, v_row_counts)
    ON CONFLICT (release_id) DO UPDATE
        SET target = EXCLUDED.target, row_counts = EXCLUDED.row_counts, applied_at = now();
END
$$;

COMMENT ON PROCEDURE os_ingest.build_indexes(text) IS
    'Builds the active table keys and indexes after a FULL import and records the release as a new chain in release_history.';
