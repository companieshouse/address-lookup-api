# db-operation

Lambda that runs Flyway database migrations against Aurora.

## FULL load commands

The manual FULL load runs as units, one per invocation, and every invocation finishes inside
15 minutes (the Lambda timeout is longer, for schema migrations). The Supply Pipeline job re-invokes
the same command until the result is `COMPLETE`.

| Command | Does |
|---|---|
| `full-status` | Read only. Reports the progress derived from the database. Always allowed. May be invoked without IDs to report the latest recorded FULL. |
| `full-import` | Runs the next import unit: `prepare`, `import:<dataset>` for each dataset, then `check`. |
| `full-build-indexes` | Runs the next index unit: `index:<name>` for each `os_control.index_definition` row, then `record-release`. Needs a complete import. |

Request: `{"command": "full-import", "dataPackage": "26094", "versionId": "158437"}`. IDs must be
1 to 20 digits and no other field is accepted. The Lambda builds the keys itself under
`landing/monthly_full/<dataPackage>/<versionId>/` in `LANDING_BUCKET` (the FULL is a version of a monthly
package, any package ID), and IAM allows reads only under `landing/monthly_full/`.

`full-status` also accepts `{"command": "full-status"}` with no IDs: for it, either both IDs are given
or neither, and without them the Lambda finds the latest FULL itself — the `mode = 'FULL'` row of
`os_stage.data_package_manifest` (the FULL preparation keeps one), which exists from `prepare` onwards,
so a part-loaded FULL reports `IN_PROGRESS` and a recorded one `COMPLETE` — and reports that release. This is the form the COU start pipeline uses to
check a FULL is fully loaded before it pins the first COU version. `full-import` and
`full-build-indexes` always require both IDs.

Every version in `landing/monthly_full/` has a FULL manifest, so the Lambda cannot tell the version
chosen for the FULL from any other monthly version: it loads the version the request names, provided
the version targets a later date than the active data. Choosing the version is the operator's
decision in the Supply Pipeline job. Set `ALLOW_FULL_LOAD=true` only for the FULL load window and
back to `false` afterwards, because a request naming a newer monthly version would replace the active
tables.

Result: `status` (`IN_PROGRESS`, `COMPLETE` or `NEEDS_ATTENTION`), `command`, `release`, `unit`,
`unitsDone`, `unitsRemaining`, `durationMs`, and for a halt `reason`, `detail` and `keys`.
`full-status` also returns `import` and `indexes` progress. `release` holds `dataPackage`, `versionId`,
`releaseId` and `target` (the FULL's productVersion, for the COU start pipeline's approval log); for a
`full-status` without IDs they are those of the FULL found, not of the request. `target` is null when
`full-status` names IDs that were never prepared.

| Reason | Status | Meaning |
|---|---|---|
| `SCAN_IN_PROGRESS` | `IN_PROGRESS` | A manifest or CSV has no `GuardDutyMalwareScanStatus` tag yet. |
| `INSUFFICIENT_TIME` | `IN_PROGRESS` | Not enough time left to start the next unit; invoke again. |
| `SCAN_NOT_CLEAN` | `NEEDS_ATTENTION` | A file is tagged with anything other than `NO_THREATS_FOUND`. Nothing is loaded. |
| `MANIFEST_NOT_FOUND`, `CSV_NOT_FOUND` | `NEEDS_ATTENTION` | The Landing file is missing. |
| `COMPLETENESS_FAILED` | `NEEDS_ATTENTION` | `full_check` found the release incomplete (SQLSTATE `AL001`). |
| `ROW_COUNT_MISMATCH` | `NEEDS_ATTENTION` | A dataset's ledger row holds a different row count from the manifest, so reloading the same CSV would change nothing. Recover by fixing the Landing CSV and deleting that dataset's `os_stage.import_ledger` row, then invoke again. A new `versionId` runs `full_prepare` again only if it targets a later date: one for the same drop is refused as `RELEASE_REJECTED`. |
| `RELEASE_LOCKED` | `IN_PROGRESS` | Another unit, the COU apply, or the database session of a killed invocation holds the release lock (`AL002`); invoke again once it ends. If it persists, find the holder in `pg_locks` (advisory lock) and end it. |
| `RELEASE_REJECTED` | `NEEDS_ATTENTION` | `full_prepare` refused the release (`AL003`): the manifest is not FULL, names another package or version, or has a missing record count, wrong schema version or CRS; or the release does not target a later date than the active data; or later releases build on it. |
| `DUPLICATE_KEY` | `NEEDS_ATTENTION` | A primary key could not be built. |
| `UNIT_TIMEOUT` | `NEEDS_ATTENTION` | The unit hit its statement timeout and rolled back. |
| `FULL_LOAD_DISABLED` | `NEEDS_ATTENTION` | `ALLOW_FULL_LOAD` is not `true`. |
| `NO_FULL_LOADED` | `NEEDS_ATTENTION` | `full-status` was invoked without IDs and no FULL has been prepared or loaded yet. Nothing changes in the database. |

The remaining time is the lesser of the Lambda's remaining time and what is left of the 15 minutes
since the invocation started. A unit only starts when the remaining time exceeds
`FULL_UNIT_BUDGET_SECONDS` (default 600). Its `statement_timeout` is set below the remaining time
(minus `FULL_STATEMENT_MARGIN_SECONDS`, default 30)
and the JDBC socket timeout above it. `FULL_STATEMENT_MARGIN_SECONDS` must be at least 11, or the
Lambda refuses to start: the socket timeout is 10 seconds below the end of the run and the JDBC driver
rounds it to whole seconds, so a smaller margin could let the socket time out before the database
cancels the unit.

Environment: `LANDING_BUCKET`, `ALLOW_FULL_LOAD` (default `false`; set per environment by Terraform),
`FULL_UNIT_BUDGET_SECONDS`, `FULL_STATEMENT_MARGIN_SECONDS`. IAM: `s3:GetObjectTagging`
and `s3:ListBucket` on `landing/monthly_full/*` only; Aurora reads the Landing files with its own role.
`migrate`, `info`, `validate` and `repair` are unchanged.
