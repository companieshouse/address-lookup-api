# FULL load parameters

A FULL load fills the active tables with one monthly FULL of package 26094. It is a manual operation. The `address-lookup-supply` pipeline in ci-pipelines runs it, one job per stage, for each environment (`cidev`, `staging`, `live`):

| Job | What it does |
|---|---|
| `<env>-full-download` | Downloads the FULL to `landing/monthly_full/26094/<versionId>/` |
| `<env>-full-extract` | Unpacks the FULL |
| `<env>-full-check-nothing-live` | Fails if a COU schedule is enabled |
| `<env>-full-approve-import` | Ops confirm the API is not serving from the active tables |
| `<env>-full-import` | Loads every dataset into the active tables |

Run the jobs in order, and load cidev first, then staging, then live. Each job continues where the last run stopped, so you can run it again after a failure. The pipeline does not start COU, write a cursor or change a schedule.

## Choose the FULL

`<env>.json` names the FULL for each environment:

```json
{
  "dataPackage": "26094",
  "versionId": "158437"
}
```

Both IDs are strings of digits; the pipeline fails on anything else. Use the latest monthly FULL version of 26094. For a later FULL, prefer a version that is already complete under `landing/monthly_full/26094/`; then the download and extract jobs complete at once.

To change the FULL, change `<env>.json` in a pull request. The commit records who chose the FULL and when.

## When a FULL is necessary

- The initial bootstrap
- A new OS data package or order (planned outage)
- Recovery after a broken COU chain (planned outage)

## Planned outage for a later FULL

1. Take the API out of service.
2. Stop COU with the COU start pipeline (ALS-196).
3. Take an RDS snapshot. There is no FULL rollback.
4. Run the `address-lookup-supply` jobs in order.
5. Start COU with the COU start pipeline (ALS-196) with `FORCE=true`.
6. Return the API to service.

## Clean up Landing

`landing/monthly_full/26094/` has no automatic expiry. Ops delete old versions manually. Do not delete the version of the loaded FULL, or a version that may be necessary for a later FULL.
