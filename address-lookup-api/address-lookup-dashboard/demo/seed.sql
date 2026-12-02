\set ON_ERROR_STOP on
BEGIN;

DO $$
BEGIN
    IF current_database() <> 'address_lookup_dashboard_demo' THEN
        RAISE EXCEPTION 'Demo history may only be loaded into address_lookup_dashboard_demo';
    END IF;
    IF EXISTS (SELECT 1 FROM os_data.release_history WHERE release_id NOT LIKE 'dashboard-demo-%')
        OR EXISTS (SELECT 1 FROM os_stage.data_package_manifest WHERE release_id NOT LIKE 'dashboard-demo-%') THEN
        RAISE EXCEPTION 'Refusing to mix demo history with real ingestion records';
    END IF;
END
$$;

INSERT INTO os_stage.data_package_manifest
    (release_id, mode, target, previous, package_id, version_id, datasets, created_at)
SELECT
    'dashboard-demo-' || sequence,
    CASE WHEN sequence = 1 THEN 'FULL' ELSE 'COU' END,
    (now() - age)::date::text,
    CASE WHEN sequence = 1 THEN NULL ELSE 'dashboard-demo-' || (sequence - 1) END,
    'DEMO-address-package',
    'DEMO-version-' || sequence,
    jsonb_build_array(
        jsonb_build_object('dataset', 'add_gb_royalmailaddress', 'file', 'DEMO-gb.csv', 'rows', gb_rows),
        jsonb_build_object('dataset', 'add_isl_royalmailaddress', 'file', 'DEMO-isl.csv', 'rows', isl_rows)),
    now() - age
FROM (VALUES
    (1, interval '28 days', 33400000, 32000),
    (2, interval '24 days', 33410000, 32040),
    (3, interval '14 days', 33420000, 32080),
    (4, interval '7 days', 33435000, 32110),
    (5, interval '2 days', 33445000, 32130),
    (6, interval '1 hour', 33450000, 32150)
) AS examples(sequence, age, gb_rows, isl_rows)
ON CONFLICT (release_id) DO UPDATE SET
    target = EXCLUDED.target, created_at = EXCLUDED.created_at;

INSERT INTO os_data.release_history (release_id, previous, mode, target, applied_at, row_counts)
SELECT release_id, previous, mode, target, created_at,
    (SELECT jsonb_object_agg(dataset ->> 'dataset', dataset -> 'rows')
     FROM jsonb_array_elements(datasets) dataset)
FROM os_stage.data_package_manifest
WHERE release_id LIKE 'dashboard-demo-%'
ORDER BY created_at
ON CONFLICT (release_id) DO UPDATE SET
    target = EXCLUDED.target, applied_at = EXCLUDED.applied_at, row_counts = EXCLUDED.row_counts;

COMMIT;
