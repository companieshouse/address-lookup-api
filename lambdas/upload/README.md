# Upload Lambda

Lambda that applies daily COU (Change Only Update) packages to the six active `os_data`
tables: Royal Mail, Built Address and Prebuild Address for GB (EPSG:27700) and ISL
(EPSG:4258).

## What it does

On each invocation (the schedule is not in this repository yet):

1. Lists `landing/daily_cou/<OS_PACKAGE_ID>/` in `LANDING_BUCKET` and keeps only
   versions whose manifest and CSVs carry the GuardDuty clean-scan tag; the versionId
   is pinned on every GET.
2. Reads its position from `os_data.release_history` and selects the earliest target
   after the last applied target (`ReleaseSelector`). A gap between releases or
   a missing predecessor ends the run as `WAITING` or `NEEDS_ATTENTION`; nothing is
   applied. A version whose manifest is not readable yet holds back
   `COU_CONTINUITY_GAP` for at most 24 hours after it landed
   (**not in the ALS-155 spec yet**; agreed 2026-12-22).
3. Validates and collapses each dataset CSV (`CouCsvReader`): the header must match the
   pinned catalog, keys and dates must be valid, and the latest change per key wins.
   End Of Life and Moved-To as the latest change delete the row. Unquoted empty fields
   are NULL, quoted empties stay empty strings, matching COPY semantics.
4. Applies the release in one JDBC transaction under
   `pg_try_advisory_xact_lock(os_ingest.release_lock_key())`. It never queues for the
   lock: a busy lock ends the run as `WAITING`. It first records the
   manifest (each dataset's expected rows from the OS `recordCount`) and the
   per-dataset ledger rows (rows read from each CSV). The completeness check then
   compares the two. A mismatch rolls the release back and ends as `NEEDS_ATTENTION`
   with `INVALID_COU`, because a pinned CSV will not change on retry. Next come the
   deletes and the upserts, with the geometry rebuilt from easting/northing (GB) or
   longitude/latitude (ISL). A value the table cannot take (unparsable, too long, or
   NULL where the column requires a value) is also `INVALID_COU`; the message names the
   key and column but never the value. Last is the `release_history` chain entry. Its
   `row_counts` carry the previous release's counts forward plus this release's
   inserts less deletes, and a table is counted directly only when the previous count
   is missing. Re-running after a release is applied ends as
   `NOTHING_TO_DO`.

The result is logged as one JSON line with `status` (`APPLIED`, `NOTHING_TO_DO`,
`WAITING`, `NEEDS_ATTENTION`) and, for attention cases, a `reason_code`
(`COU_TOO_LARGE`, `COU_CONTINUITY_GAP`, `NO_FULL_LOADED`, `ACTIVE_KEYS_MISSING`,
`SCHEMA_UNSUPPORTED`, `INVALID_COU`). The CloudWatch metric filter and alarm on
`reason_code` are still to be delivered; `terraform/groups/acquisition/alarms.tf` has
only the Lambda error alarm.

It connects as the `als_upload` role, granted by `V2026.006` and `V2026.011`: apply
permissions on the six tables plus `release_history`, and nothing else — no TRUNCATE,
no DDL. Credentials come from the Parameter Store JSON at `DB_CREDENTIALS_PARAMETER`.

## Configuration

See the [root README](../../README.md) "Upload Lambda" section for the full variable
table (`LANDING_BUCKET`, `OS_PACKAGE_ID`, `AWS_REGION`, `DB_CREDENTIALS_PARAMETER`,
`UPLOAD_MAX_ROWS`, `UPLOAD_TIME_MARGIN_SECONDS`, `UPLOAD_JDBC_BATCH_SIZE`).

## Build

```bash
make package-upload-lambda version=1.2.3   # produces address-lookup-upload-1.2.3.zip
```

## Test

```bash
make test-upload-lambda                    # unit tests
make test-upload-lambda-integration        # Testcontainers ITs against real migrations (Docker required)
```

The integration tests (`UploadCouApplyIT`) run the repository's Flyway migrations on
PostGIS, create the `als_upload` role before migrating so the grant migrations apply,
and prove the chain, rollback, precondition, idempotency, locking and grant behaviour
against the real schema.
