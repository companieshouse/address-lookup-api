# Database

Flyway SQL lives in `migrations/`. Local-only seed data lives in `local/` and is never packaged for
deployed environments. See the root `README.md` for how to build, run and test.

## Bootstrap rule

A release is either `FULL` (a complete copy of the dataset) or `COU` (a change-only update that
must be applied on top of the release named in its `previous` field).

`os_data.release_history` records every release applied to the active tables. When it has **no
rows**, the database holds no baseline, so a `COU` has nothing to build on. In that state only a
`FULL` release is accepted. Once a `FULL` has been applied, later `COU` releases are accepted in
order.

The rule is documented here and in `V2026.003` (where `release_history` is created); it is not enforced by a database constraint. The
release workflows must check it using `os_data.release_history`.

## Migration baseline

`migrations/` is a clean baseline (`V2026.001` to `V2026.007`) plus the FULL load procedures
(`V2026.008`): every object is created in its final
shape, with no create-then-alter, and each file carries a `Jira:`/`Purpose:` header.

| Version | Content |
|---------|---------|
| `V2026.001` | PostGIS, the guarded `aws_s3` extension, and the schemas `os_control`, `os_stage`, `os_data`, `os_ingest`, `address_lookup` |
| `V2026.002` | `os_control.schema_contract` and `index_definition`, with rows for all six datasets |
| `V2026.003` | The six active `os_data` tables (no primary keys or indexes) and `release_history` |
| `V2026.004` | `os_stage.data_package_manifest` and `import_ledger` |
| `V2026.005` | Completeness functions, the advisory lock keys, `os_control.create_active_indexes()`, `os_ingest.read_landing_json` and `build_full_geometry` |
| `V2026.006` | `als_upload` role grants |
| `V2026.007` | The `address_lookup.address_lookup` view |
| `V2026.008` | `os_ingest.import_version` and `os_ingest.build_indexes`, the manual FULL load procedures (ALS-189) |
| `V2026.009` | Adds `description` to `address_lookup.address_lookup` for response filtering (ALS-179) |
| `V2026.010` | Replaces the FULL load procedures with one-unit-per-transaction procedures `full_prepare`, `full_import_dataset`, `full_check`, `full_build_index` and `full_record_release` (ALS-195) |
| `V2026.011` | `als_upload` COU apply grants: DML on the six active tables, append to `release_history`, read of `os_control.schema_contract` (ALS-155) |

There are no `os_prev` or `os_stage_full` schemas, no per-dataset staging tables and no `promote`
procedure: a FULL is a manual load that only runs when nothing is live, so it loads straight into the
active tables.

### FULL load (ALS-189, ALS-195)

The FULL load is a list of units, each one procedure call in its own transaction. The db-operation
Lambda runs one unit per invocation (`full-import`, `full-build-indexes`; see
`lambdas/db-operation/README.md`) and works out the next unit from the database alone. The Lambda
builds the Landing keys and checks the GuardDuty scan tags before calling the procedures.

```sql
CALL os_ingest.full_prepare('<data package>', '<version>', '<landing bucket>', '<region>',
    'landing/monthly_full/<data package>/<version>/manifest/data_package_manifest.json');
CALL os_ingest.full_import_dataset('<release id>', '<dataset>', '<landing bucket>', '<region>',
    'landing/monthly_full/<data package>/<version>/downloads/<dataset>/<dataset>.csv');  -- once per dataset
CALL os_ingest.full_check('<release id>');
CALL os_ingest.full_build_index('<release id>', '<index name>');  -- once per os_control.index_definition row, keys first
CALL os_ingest.full_record_release('<release id>');
```

- `full_prepare` reads the manifest from Landing and validates it (FULL, package and version, record
  counts, schema versions, CRS), rejects a release that targets the same or an earlier date than the
  active release or another prepared FULL (every rejection fails with SQLSTATE `AL003`), deletes the
  ledger rows and FULL manifests of every other release, because the tables no longer hold their data
  and a delayed retry of a superseded release must be refused as not prepared, and records the
  manifest.
- `full_import_dataset` drops the dataset's keys and indexes, truncates the active table, loads
  `<dataset>.csv`, builds the geometry from the coordinates and records the ledger row. Only the six
  main CSVs are read.
- `full_check` is the completeness check; it fails with SQLSTATE `AL001`.
- `full_build_index` builds one key or index (primary keys first). `full_record_release` requires a
  complete import whose row counts still match the active tables, with no row from another release,
  analyses the tables and records the release in `release_history` as a new chain (`previous` NULL)
  with the per-dataset row counts.
- Every unit can be re-run: a unit that was killed rolled back, so it is simply run again.
  Re-importing a release already in `release_history` removes its history row until
  `full_record_release` records it again; it is refused when a later release builds on it.
- Each unit takes `pg_try_advisory_xact_lock(release_lock_key())` and fails with SQLSTATE `AL002` if
  it is held; the db-operation Lambda reports that as `IN_PROGRESS`, so it is invoked again. The lock
  is released when the unit's transaction ends, so a failure never leaves it
  held. No unit commits itself; the caller owns the transaction.
- The procedures keep the `os_ingest` schema; renaming them (for example to `ngd_full`) is to be
  agreed in review.

Environments that ran the earlier 18-migration history cannot validate against this baseline. Drop and
recreate the database, run `db-bootstrap`, then `db-operation`. Locally run
`make db-reset CONFIRM=address_lookup`. Branches that add migrations must rebase onto the latest main branch
and use the next sequential migration version.

## Active table keys and indexes

The active tables are created **without** primary keys or indexes, so a load does not pay for index
maintenance. `os_control.index_definition` records the primary key and postcode index of every
dataset, and `CALL os_control.create_active_indexes()` builds them: primary keys first, then the
indexes, then `ANALYZE` on the six tables. It is idempotent, so a second call changes nothing, and it
fails when the data breaks a key (for example a duplicate `udprn`).

Deployed environments call it after a FULL load. Locally, `local/afterMigrate.sql` is a Flyway callback
that calls it at the end of every migrate, after the CSV and `R__seed_*.sql` seeds, so a seed with a
clashing key fails start-up. The callback is only on the local Flyway locations; the packaged
`db/migrations` location never contains it.

## Datasets

`os_control.schema_contract` registers six datasets, each with its `schemaVersion`, the name of its
active table in `os_data` (`active_table`) and an `enabled` flag. All six are enabled, so a FULL
manifest must carry a `recordCount` for each of them.

| Dataset | Schema | Active table | SRID |
|---------|--------|--------------|------|
| `add_gb_royalmailaddress`, `add_isl_royalmailaddress` | 2.0 | `<dataset>_v2` | 27700 / 4258 |
| `add_gb_builtaddress`, `add_gb_prebuildaddress` | 3.0 | `<dataset>` | 27700 (easting/northing NOT NULL) |
| `add_isl_builtaddress`, `add_isl_prebuildaddress` | 3.0 | `<dataset>` | 4258 (easting/northing nullable) |

The schema 3.0 tables follow the OS DDL (`OrdnanceSurvey/osngd-resources`) column for column plus
`release_id`. Their `_altadd`, `_rltenty` and `_otrclass` sub-tables are extract-only and are not
created. Every dataset has a primary key (`udprn` for Royal Mail, `uprn` for NGD) and a postcode index
in `os_control.index_definition` (the index list is to be agreed in review). The schema 3.0 tables are
not in the `address_lookup` view and have no local seed data.

## Prerequisites and operating notes

- **Aurora only:** `aws_s3` and `aws_commons` must exist. `db-bootstrap` installs them as the master
  user and grants the schema owner `USAGE` on both schemas and `EXECUTE` on their functions
  (`V2026.001` only tries, because the schema owner is not in `rds_superuser`). The cluster needs the
  `s3Import` role from `terraform/groups/aurora`, with read on Landing and `kms:Decrypt` on the bucket key.
- **Locks.** `os_ingest.release_lock_key()` is the advisory lock key for anything that changes the
  active tables: the Upload COU apply and every FULL load unit take it with `pg_try_advisory_xact_lock`.
  `os_ingest.import_lock_key()` is no longer used by the FULL load.
