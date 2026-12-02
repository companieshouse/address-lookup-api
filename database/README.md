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

`migrations/` is a clean baseline (`V2026.001` to `V2026.007`): every object is created in its final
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

There are no `os_prev` or `os_stage_full` schemas, no per-dataset staging tables and no `promote`
procedure: a FULL is a manual load that only runs when nothing is live, so it loads straight into the
active tables. `os_ingest.import_version` and `build_indexes` are not part of the baseline; they are
re-added by the FULL load work (ALS-189).

Environments that ran the earlier 18-migration history cannot validate against this baseline. Drop and
recreate the database, run `db-bootstrap`, then `db-migrate`. Locally run
`make db-reset CONFIRM=address_lookup`. Branches that add migrations (for example ALS-179) must rebase
onto the baseline and renumber their versions after `V2026.007`.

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
  active tables (the Upload COU apply takes it with `pg_advisory_xact_lock`).
  `os_ingest.import_lock_key()` serialises FULL import runs and is always taken first.
