-- Jira: ALS-188
-- Purpose: Add the release completeness check, advisory lock keys, active index builder and load helpers.
-- Author/team: Address Lookup Service
-- Date: 2026-12-01
-- Compares the manifest files and row counts with the import ledger for one release.
CREATE FUNCTION os_ingest.check_release_completeness(p_release_id text)
RETURNS TABLE (dataset text, file text, expected_rows bigint, loaded_rows bigint, status text)
LANGUAGE sql
STABLE
AS $$
    WITH expected AS (
        SELECT e.dataset, e.file, e.rows
        FROM os_stage.data_package_manifest m,
            LATERAL jsonb_to_recordset(m.datasets)
                AS e(dataset text, file text, rows bigint)
        WHERE m.release_id = p_release_id
    )
    SELECT
        COALESCE(e.dataset, l.dataset),
        COALESCE(e.file, l.file),
        e.rows,
        l.rows,
        CASE
            WHEN e.file IS NULL THEN 'UNEXPECTED'
            WHEN l.file IS NULL THEN 'MISSING'
            WHEN e.rows IS DISTINCT FROM l.rows THEN 'ROW_COUNT_MISMATCH'
            ELSE 'OK'
        END
    FROM expected e
    FULL JOIN os_stage.import_ledger l
        ON l.release_id = p_release_id AND l.dataset = e.dataset AND l.file = e.file
    WHERE l.release_id = p_release_id OR l.release_id IS NULL
$$;

-- True only when the manifest exists and every file is loaded with the expected rows.
CREATE FUNCTION os_ingest.is_release_complete(p_release_id text)
RETURNS boolean
LANGUAGE sql
STABLE
AS $$
    SELECT EXISTS (SELECT 1 FROM os_stage.data_package_manifest WHERE release_id = p_release_id)
        AND NOT EXISTS (
            SELECT 1 FROM os_ingest.check_release_completeness(p_release_id) c
            WHERE c.status <> 'OK'
        )
$$;

-- Transaction-level advisory lock key that serialises anything that changes the active tables.
-- The Upload COU apply and the FULL load take it with pg_advisory_xact_lock.
-- 4279379 is the ASCII bytes of 'ALS' (0x414C53).
CREATE FUNCTION os_ingest.release_lock_key()
RETURNS bigint
LANGUAGE sql
IMMUTABLE
PARALLEL SAFE
AS $$
    SELECT 4279379::bigint
$$;

COMMENT ON FUNCTION os_ingest.release_lock_key() IS
    'Advisory lock key held (pg_advisory_xact_lock) by the FULL load and by the Upload COU apply.';

-- Transaction-level advisory lock key that serialises FULL import runs. Always taken before
-- release_lock_key() when both are needed.
-- 4279380 is the key above plus one.
CREATE FUNCTION os_ingest.import_lock_key()
RETURNS bigint
LANGUAGE sql
IMMUTABLE
PARALLEL SAFE
AS $$
    SELECT 4279380::bigint
$$;

COMMENT ON FUNCTION os_ingest.import_lock_key() IS
    'Advisory lock key held (pg_advisory_xact_lock) by FULL import runs.';

-- Creates the primary keys and indexes recorded in os_control.index_definition on the active
-- tables, then analyses them. Safe to re-run: a key or index that already exists is left alone, so a
-- second call changes nothing. Primary keys are built first. A duplicate key value fails the call.
-- Called by the local afterMigrate callback, and by the FULL load once the data is in.
CREATE PROCEDURE os_control.create_active_indexes()
LANGUAGE plpgsql
AS $$
DECLARE
    r record;
    v_table regclass;
BEGIN
    FOR r IN
        SELECT table_name, index_name, index_type, definition
        FROM os_control.index_definition
        ORDER BY (index_type = 'primary_key') DESC, table_name, index_name
    LOOP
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
    END LOOP;

    FOR v_table IN
        SELECT DISTINCT ('os_data.' || active_table)::regclass
        FROM os_control.schema_contract
    LOOP
        EXECUTE format('ANALYZE %s', v_table);
    END LOOP;
END
$$;

COMMENT ON PROCEDURE os_control.create_active_indexes() IS
    'Creates the primary keys and indexes in os_control.index_definition on the active tables; idempotent.';

-- Reads one JSON object from Landing. aws_s3 can only import table rows, so the file is loaded
-- one line per row using delimiter and quote bytes that cannot occur in JSON text.
CREATE FUNCTION os_ingest.read_landing_json(p_bucket text, p_key text, p_region text)
RETURNS jsonb
LANGUAGE plpgsql
AS $$
DECLARE
    v_json jsonb;
BEGIN
    DROP TABLE IF EXISTS pg_temp.landing_json_lines;
    CREATE TEMPORARY TABLE landing_json_lines (line text) ON COMMIT DROP;
    PERFORM aws_s3.table_import_from_s3(
        'pg_temp.landing_json_lines', 'line',
        '(format csv, delimiter E''\x02'', quote E''\x01'', encoding ''UTF8'')',
        p_bucket, p_key, p_region);
    SELECT string_agg(line, E'\n' ORDER BY ctid)::jsonb INTO v_json FROM pg_temp.landing_json_lines;
    IF v_json IS NULL THEN
        RAISE EXCEPTION 'Landing file s3://%/% is empty', p_bucket, p_key;
    END IF;
    RETURN v_json;
END
$$;

-- Replaces the text geometry column of a table with a point built from the dataset's coordinate
-- columns. A null coordinate leaves a null point, which the NOT NULL column rejects.
-- Rewrites the table once (ALTER COLUMN ... TYPE).
CREATE FUNCTION os_ingest.build_full_geometry(p_stage regclass, p_srid integer)
    RETURNS void
    LANGUAGE plpgsql
AS
$$
DECLARE
    v_x text;
    v_y text;
BEGIN
    CASE p_srid
        WHEN 27700 THEN v_x := 'easting'; v_y := 'northing';
        WHEN 4258 THEN v_x := 'longitude'; v_y := 'latitude';
        ELSE RAISE EXCEPTION 'No coordinate columns are defined for EPSG:%', p_srid;
        END CASE;
    EXECUTE format(
            'ALTER TABLE %s ALTER COLUMN geometry TYPE public.geometry(Point, %s) '
                || 'USING public.ST_SetSRID(public.ST_MakePoint('
                || '%I::double precision, %I::double precision), %s)',
            p_stage, p_srid, v_x, v_y, p_srid);
END
$$;

COMMENT ON FUNCTION os_ingest.build_full_geometry(regclass, integer) IS
    'Builds the geometry of a table from easting/northing (27700) or longitude/latitude (4258).';
