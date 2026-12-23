# address-lookup-api

The Address Lookup API supplies Companies House services, including CHIPS
and frontend services, with address data looked up by postcode. The Spring
Boot service reads Royal Mail address records from PostgreSQL/PostGIS and
returns either structured address details or the existing legacy format.

Ordnance Survey is the upstream data source. Separate acquisition and import
modules handle downloading, validating and loading that data into the
database. Postcode requests query PostgreSQL directly; they do not call OS
live or use PostgreSQL as a fallback cache.

The API exposes three lookup endpoints:

- `GET /address-lookup-api/addresses?postcode=...`: structured address records, including
  identifiers and coordinates, with the requested postcode and result count.
  Returns HTTP 404 for an empty postcode or one containing spaces or special
  characters, and HTTP 400 for other malformed postcodes.
- `GET /multiple-addresses/{postcode}`: a list of legacy addresses with
  premise, address lines, post town and country.
- `GET /postcode/{postcode}`: one legacy address without premise, or HTTP
  404 when no address is found.

The two legacy endpoints use the same paths as the legacy postcode lookup
service, with no `/address-lookup-api` prefix, so that callers can switch to
this API without changes.

## API description

[OpenAPI 3.1 specification for the legacy endpoints](address-lookup-api/docs/openapi.yaml)
documents `/postcode/{postcode}`, `/multiple-addresses/{postcode}`, their
missing-postcode responses and `/healthcheck`, including response bodies,
status codes and headers. Its server URL points to the public legacy postcode
lookup service, where `WF27QD` is available.

The specification describes the public legacy postcode lookup service's
`204 No Content` response from `/healthcheck`. The new address-lookup-api
service instead returns `200 OK` with an empty body, checked separately by
its controller tests.

Changes to a legacy endpoint, status code or `LegacyAddress` must also update
`address-lookup-api/docs/openapi.yaml`.

Run `make lint-openapi` to check the specification with Redocly. It also runs
in the CI dependency-check job before PR analysis and requires Node.js 20.19+
and npm 10+. `make build` and `make test-unit` do not require Node.js.
The API unit tests check actual postcode lookup responses against the
specification using MockMvc and the OpenAPI 3.1 JSON Schema dialect.

Local development uses the repository's PostGIS container. Royal Mail seed
data is downloaded from the OS API (`OS_API_KEY` required) by
`make db-reset`; no CSV is committed.

## Concourse pipeline commands

From the repository root, use `make install-fly` to install the server-matched
Concourse CLI on Apple Silicon macOS. This downloads a temporary binary and
uses `sudo install` to replace `/usr/local/bin/fly`.

```bash
make concourse-status
make concourse-status NODE=build-test-analyse
make concourse-status NODES='["build-test-analyse", "source-code"]'
make concourse-status NODES=build-test-analyse,source-code STATUS=orange
make concourse-status STATUS=red
make concourse-status STATUS=red OUTPUT=json
make concourse-status OUTPUT=yaml
```

Status commands read all jobs and resources in the
[Address Lookup API pipeline](https://ci-platform.companieshouse.gov.uk/teams/team-development/pipelines/address-lookup-api)
using curl and jq, without requiring fly or login. They do not change the
pipeline. Green means succeeded, red means failed/errored/aborted, and orange
means started/pending. Nodes without results or paused nodes are shown as
unknown; resource timestamps show when checks last ran.
Use `OUTPUT=human` (default), `OUTPUT=json` or `OUTPUT=yaml`; Make reserves
`-o` for another purpose. The script supports `-o` when invoked directly.
See [COMMANDS.md](COMMANDS.md#concourse) for filtering, prerequisites and
installation details.

## Running locally

Clone this repository and run Make commands from its root. A separate
`docker-chs-development` checkout, `chs-dev` and Tilt are not required.

Install Java 25+, Maven, Make, Bash, Node.js 20.19+ with npm 10+, `jq`,
`curl`, `lsof` and `ps`, and ensure
Maven can access the project's dependency repositories. Docker must be
running with Docker Compose v2 available.

```bash
make start
```

On the first start, this starts PostGIS on port `5433`, builds the API,
applies Flyway migrations and local seeds, and waits for the API health
check. The API runs in the background on port `8080` by default; use
`make start LOCAL_API_PORT=8081` if another service owns that port.

Use `make api-restart` to rebuild and restart the API after source changes,
and `make stop` when finished to stop the managed API and PostGIS.
See [COMMANDS.md](COMMANDS.md) for the available Make operations.

Local Royal Mail data comes from OS CSV files. `make db-reset
CONFIRM=address_lookup` runs `scripts/fetch-os-csv.sh`, which downloads the
newest FULL CSV version of the "Address Lookup Service Data v2" package into
the git-ignored `database/local/data/`, then starts the API with the
local-only Java Flyway migrations (`db.local.java`, location
`classpath:db/local/java`). They bulk-load `add_gb_royalmailaddress` and
`add_isl_royalmailaddress` into the v2 tables with release marker `local`,
replacing only those rows. Geometry is built from easting/northing (GB, SRID
27700) or longitude/latitude (ISL, SRID 4258) using the SRID of the table
column. Each migration uses the Flyway connection and transaction: every CSV
row is staged first, then duplicate `udprn` rows are removed last (newest
`versiondate`/`entrydate` kept) and the number removed is logged. The
migrations are repeatable. Their checksum comes from the version marker
`<dataset>.csv.version` (`<packageId>/<versionId>`) written by the download
script, so a new OS version is re-applied; without a marker (the fixtures) it is
a hash of the CSV contents, so an edited fixture is re-applied. Restarting with
no change reloads nothing; a missing CSV is skipped and logged. The seed classes live in
`address-lookup-api/src/local/java` and are compiled as test sources, so the
production jar and image contain no seed code, local SQL or CSV. Only
`-Plocal-seed` (used by `scripts/local-services.sh`) builds them into a local
jar and gives `postgresql` compile scope. A full load is about 33 million rows and takes
about 12 minutes. It needs `OS_API_KEY` (environment or `../.env`) and the
script checks free disk space first (override with `MIN_FREE_KB`); allow at
least 60 GB, including the Docker volume for staging table, tables and indexes.
`make db-reset` downloads first and leaves the database and cached CSVs
unchanged if that fails, then shows seed progress and waits with no timeout.
Re-running it refreshes the full data. For no key and no download use
`make db-reset CONFIRM=address_lookup FIXTURES=1`, which loads the committed
fixture CSVs; to change them, edit the CSVs in `src/test/resources/seed-csv`
(keep the header row and every postcode the tests use) and run
`make test-integration`. `make test-postcodes` checks every postcode on fixture
data and a reproducible sample on full data. `database/README.md` is not used.
Integration tests use small fixture CSVs from `src/test/resources/seed-csv`.
The CSVs and the Java migrations are excluded from the production migration
package.

For an existing checkout using the former separate Cardiff seed, run
`make clean` before rebuilding to remove obsolete packaged SQL. If a disposable
local database has already applied that removed repeatable migration, recreate
it with `make db-reset CONFIRM=address_lookup` rather than repairing Flyway
history. This deletes the local database and its data; never run it against a
shared database.

The API uses Flyway migrations from `classpath:db/migrations` when
`FLYWAY_ENABLED=true`; the base configuration defaults to disabled when the
variable is unset. The `local` profile explicitly enables Flyway and adds local
seed files under `classpath:db/local`. Non-local startup with the variable
unset does not create `flyway_schema_history`; environments that use a separate
migration runner should leave the API flag unset. The API package includes the
SQL feed from `database/` without copying or modifying those files.

For an isolated startup and health check, run:

```bash
make test-smoke
```

The helper requires Java, Maven, `curl`, and Docker Compose v2. It starts PostGIS
through `docker compose -f compose.yaml up -d --wait postgres`, creates a
uniquely named temporary database, builds the API with tests skipped, starts
the executable JAR directly with the local profile,
and waits up to 90 seconds for HTTP 200 from
`/address-lookup-api/healthcheck`. It also verifies that Flyway recorded at
least one migration in the temporary database. It then stops the API process
it started, drops only that temporary database, and verifies its removal. The
helper starts its API on an OS-assigned port and checks that specific endpoint,
so an existing development API can remain running on port 8080. The default
`address_lookup` database and `~/.pgpass` are not used or modified. Set
`SPRING_DATASOURCE_USERNAME` or `SPRING_DATASOURCE_PASSWORD` only when the
local Compose credentials have been changed. The health-check timeout and poll
interval can be set with `LOCAL_API_STARTUP_TIMEOUT_SECONDS` and
`LOCAL_API_HEALTH_POLL_INTERVAL_SECONDS`.

Production database packages are built from `database/migrations/` with
`make package-db-schema version=<version>`. The local-only seed files under
`database/local/` are not included.

Run the database feed layout checks and fresh-PostGIS integration test with
`make test-flyway`. Docker is required. API integration tests use Flyway with
both `classpath:db/migrations` and `classpath:db/local`.

Integration tests (classes named `*IT`, e.g. `MultipleAddressesControllerIT`) are
run by Failsafe, not Surefire. `make test-unit` does **not** run them, so a
passing unit suite does not establish that the integration tests pass.
Integration tests require Docker and use disposable PostGIS containers;
the shared local PostGIS database does not need to be running.

Before pushing, run the unit and API integration suites from a clean build
to avoid stale compiled classes hiding failures:

```bash
make clean test
```

To run either suite separately:

```bash
make test-unit
make test-integration
```

Look up addresses by postcode:

Postcode query values use uppercase letters and omit spaces; response values
retain their display formatting.

```bash
curl "http://localhost:8080/address-lookup-api/addresses?postcode=WF27QD"
```

Look up addresses in the legacy response format:

```bash
curl "http://localhost:8080/multiple-addresses/WF27QD"
curl "http://localhost:8080/postcode/WF27QD"
```

The local PostGIS database is exposed on port `5433` to avoid clashing with any
existing Postgres running on the default `5432` port. Every environment must
provide a PostgreSQL datasource. Credentials must allow Flyway to apply
pending migrations wherever API startup is configured to run them. Local seed
files are not part of the production package.

## Top 5 commands to operate the api

Run these commands from the repository root:

| Command | Purpose |
| --- | --- |
| `make start` | Start PostGIS and the API with local seeds. |
| `make stop` | Stop the managed API and PostGIS. |
| `make api-restart` | Rebuild and restart the API after source changes. |
| `make test` | Run unit and API integration tests; Docker is required. |
| `make tidy FILE=path/to/YourFile.java` | Format a changed Java file using Spotless. |

See [COMMANDS.md](COMMANDS.md) for the full command reference and options,
and [EDITOR.md](EDITOR.md) for editor setup and integrations.

## Sample HTTP requests

`http/rest-api.http` holds sample requests for the API and the Ordnance Survey download API. See
[docs/rest-api-http.md](docs/rest-api-http.md) for how to run it in IntelliJ with your own OS API key.

`http/rest-api-validation.http` holds error and edge-case checks (run with
`npx httpyac send --all http/rest-api-validation.http`). `http/external-api-comparison/` holds an
IntelliJ HTTP Client script that checks the local `multiple-addresses` and `postcode` endpoints behave like the
public postcode lookup service (same status codes; for 200 responses, the same shape and emptiness). Run the whole
`external-api-comparison.http` file against a running local API loaded with `LU49PJ` and `WF27QD`.

## Environment variables

Configure only the settings for the component you run. The database-backed
API does not require `OS_API_KEY`; its lookups read only the database.
`make db-reset` does require it (environment or `../.env`) because it
downloads the Royal Mail CSVs for the local seed. Acquisition and Upload settings
below apply to the separate upstream pipeline.

Supply secrets through the approved environment or secret store. Do not put
real API keys, passwords or tokens in this README or commit them to Git.

### API runtime

These settings are declared in `address-lookup-api/src/main/resources/application.properties`
and `application-local.properties`.

| Variable | Purpose | Default or requirement |
| --- | --- | --- |
| `SERVER_PORT` | Spring Boot HTTP port. | `8080`; Make-managed startup uses `LOCAL_API_PORT` instead. |
| `EXCLUDE_NOT_YET_BUILT` | Excludes rows whose Royal Mail description is `Not Yet Built` from API responses when `true`. | `true` |
| `API_LOCAL_URL` | Configures `api.api-local-url`. | `localhost` |
| `SPRING_DATASOURCE_URL` | PostgreSQL JDBC URL. | Local profile: `jdbc:postgresql://localhost:5433/address_lookup`; otherwise provide datasource configuration. |
| `SPRING_DATASOURCE_USERNAME` | PostgreSQL username. | Local profile: `postgres`; otherwise provide datasource configuration. |
| `SPRING_DATASOURCE_PASSWORD` | PostgreSQL password. | Local profile: `postgres`; otherwise supply securely. |
| `FLYWAY_ENABLED` | Enables API startup migrations in the base profile. | `false`; the local profile explicitly enables Flyway. |
| `DOCKER_COMPOSE_ENABLED` | Enables Spring Boot's Docker Compose integration. | Base profile: `false`; local profile: `true`. Make-managed startup explicitly disables it and manages PostGIS itself. |

### OS acquisition

These settings are declared in `lambdas/shared/src/main/resources/acquisition.properties`.
Configure the bucket, event bus and package settings for the acquisition
handlers that use them; they are not API startup requirements.

| Variable | Purpose | Default or requirement |
| --- | --- | --- |
| `OS_API_KEY` | Name of the Parameter Store SecureString (not the key itself, and not an ARN) holding the OS API key, e.g. `/address-lookup/<env>/acquisition/os-api-key`. Terraform copies the key from Vault. It is read at cold start and re-read every 15 minutes, so a rotated key is picked up without a redeploy. It is never set in the environment. | No default; required when the OS client is used. |
| `FEED` | Download and Extraction function feed: `MONTHLY` or `COU`. `MONTHLY` selects `monthly_full` Landing keys. A FULL payload is accepted only when `FEED` is `MONTHLY`. | No default. Download and Extraction fail at start-up when it is missing or invalid. |
| `OS_PACKAGE_ID` | OS data package of the Download and Extraction function, for example `26094`. A FULL payload must name this package. | No default. Download and Extraction fail at start-up when it is missing. Download also fails when it is not digits only. |
| `CONTROL_BUCKET` | Unscanned storage for acquisition cursors and operational control state. | Unset; configure for handlers using control storage. |
| `LANDING_BUCKET` | GuardDuty-scanned storage for manifests and downloaded or extracted data. | Unset; configure for handlers using landing storage. |
| `EVENT_BUS` | EventBridge bus for acquisition commands. | No default; required when publishing commands. |
| `UPLOAD_PART_SIZE_MB` | Extraction multipart part size, 8-256. Pooled buffers use part size x `UPLOAD_PARALLELISM` x 2 and must fit in half the heap. | `32` |
| `UPLOAD_PARALLELISM` | Extraction concurrent part uploads, 1-16. | `8` |
| `MAX_ZIP_BYTES` | Maximum ZIP size in bytes. | `21474836480` (20 GiB) |
| `MAX_EXTRACTED_BYTES` | Maximum extracted size in bytes. | `1073741824` (1 GiB) |
| `ACQUISITION_SWEEP_LIMIT` | Acquisition reconciliation sweep limit. | `20` |
| `ROYAL_MAIL_SCHEMA` | Configured Royal Mail dataset schema version. | `2.0`; must agree with the pinned release contract. |
| `NGD_ADDRESS_SCHEMA` | Configured built address and pre-build address dataset schema version. | `3.0`; must agree with `os_control.schema_contract`. |

Discovery attempts every configured daily package, reporting package-specific failures
after the remaining packages have been attempted. Monthly FULL extraction derives its
Landing keys with `KeyLayout` and uses `extraction.monthly.dataset-policies` in
`acquisition.properties`; its S3 prefixes cannot be configured.
Download skips an existing ZIP only
when its supplier MD5 and current S3 version match the stored checksum evidence;
missing or stale artefacts are overwritten at the deterministic key.
FULL ZIP extraction uploads only the primary `<dataset>.csv`; recognised ancillary CSV
members are skipped without inflating them. The separate `orderSummary.json` files
are still copied. Extraction waits until the ZIP and order summary for every dataset
declared in the completion manifest are present before initialising unpack state.
Extraction responses echo the request mode and configured feed, and identify the
version as `{"data_package":"24833","version_id":"150450"}`. `reason` is null except
for `NEEDS_ATTENTION`; file-level failures contain `file`, `needsAttention`
(`true`) and `lastError` (the rejection code). A feed mismatch has
`reason: FEED_MISMATCH` and an empty `failed` list. Before any files are
discovered, `filesDone` and `filesRemaining` are both `0`.
The retired Scan Lambda has been removed from the repository; its
`uk.gov.companieshouse.address-lookup.ingest` notifications stay retired. FULL
extraction checks Landing scan tags directly instead of consuming `ExtractRequested`
or publishing `DatasetReady`, `ManifestReady` and `StepRejected`.
COU extraction and dispatch are out of scope and require a separate implementation.
Check deployed EventBridge rules and Step Functions for consumers of the retired source
before rollout; this repository does not define those integrations.
On retry, a completed ZIP member with an unchanged output version is skipped without
re-inflating its payload; missing outputs are recovered from the pinned ZIP. Outputs
without member checkpoints are verified through the idempotent upload path before adoption.
Existing in-progress FULL versions with ancillary member checkpoints
must finish under the old policy before switching to this one; completed outputs are
not removed automatically.

Extraction invocations fail with `TransientExtractionException` when a re-invocation can
succeed (S3 5xx or 429 responses, AWS SDK client errors, other I/O errors) and
`PermanentExtractionException` otherwise, including invalid ZIPs, CSV header mismatches
and missing primary CSVs.
This repository does not define the Step Function that invokes extraction, so nothing
here acts on the split yet; its retry policy must be agreed against these names.

### Upload Lambda

The Upload Lambda (`lambdas/upload`) applies daily COU packages to the six active
`os_data` tables. It reads only `landing/daily_cou/<packageId>/<versionId>/`, selects
the earliest target after the last applied release, validates and collapses
each dataset CSV (latest change per key wins; End Of Life and Moved-To delete), and
applies the release inside one JDBC transaction under
`pg_try_advisory_xact_lock(os_ingest.release_lock_key())`; it never queues for the lock, and
ends as `WAITING` when the lock is busy. Every apply records the
manifest, per-dataset ledger rows and a `release_history` chain entry (`previous`
points at the preceding FULL or COU release). The completeness check compares the
ledger with each dataset's OS manifest `recordCount` before any table changes. A
mismatch, or a value an active table rejects, rolls the release back as
`NEEDS_ATTENTION` with `INVALID_COU`. Re-running after a
release is applied ends as `NOTHING_TO_DO`; a release whose predecessor has not been applied waits.

These settings are declared in `lambdas/upload/src/main/resources/upload.properties`
and injected by `terraform/groups/acquisition`; they are not API startup requirements.

| Variable | Purpose | Default or requirement |
| --- | --- | --- |
| `LANDING_BUCKET` | Acquisition bucket holding scanned COU packages. | Required. |
| `OS_PACKAGE_ID` | The single OS data package Upload applies (one safe path component). | Required; `26088` in production. |
| `AWS_REGION` | AWS region used by S3 and Parameter Store clients. | Required; normally supplied by Lambda. |
| `DB_CREDENTIALS_PARAMETER` | Parameter Store path holding the `als_upload` JSON credentials. | Required. |
| `UPLOAD_MAX_ROWS` | Maximum collapsed rows held in memory per invocation. | `500000` |
| `UPLOAD_TIME_MARGIN_SECONDS` | Seconds of timeout margin reserved before the Lambda deadline. | `120` |
| `UPLOAD_JDBC_BATCH_SIZE` | Rows per upsert statement, capped further so one statement stays within PostgreSQL's 65,535 bind parameters (about 1,100 rows). Deletes always use chunks of 10,000 keys. | `500` |

An invocation ends as `APPLIED` or `NOTHING_TO_DO` (healthy), `WAITING` (a later run
should retry), or `NEEDS_ATTENTION` with a `reason_code` for a CloudWatch metric filter
to alarm on (delivered with the Upload Terraform): `COU_TOO_LARGE`, `COU_CONTINUITY_GAP`, `NO_FULL_LOADED`,
`ACTIVE_KEYS_MISSING`, `SCHEMA_UNSUPPORTED` or `INVALID_COU`.

### Landing key layout

Landing key support recognises all six Royal Mail, Built Address and Prebuild Address
feature types, including package `26088`. Primary FULL CSVs use
`landing/<feed>/<packageId>/<versionId>/downloads/<feature type>/<feature type>.csv`,
matching the FULL database loader. COU CSVs and optional FULL side files use
`landing/<feed>/<packageId>/<versionId>/downloads/<feature type>/<entry>.csv`.
`KeyLayout` puts every Landing key under `landing/` and every Control key (cursors,
checksum evidence) under `control/`, the fixed prefixes of the acquisition bucket in
`terraform/groups/s3`.
`KeyLayout.LandingObject.isMainCsv()` identifies `<feature type>.csv`; other safe
CSV entry names are supported as sub-tables. FULL versions extracted with the earlier
flat primary-CSV layout need their output relocated or re-extracted before database import;
old unpack checkpoints that refer to flat outputs must be reset before re-extraction.

### Database bootstrap Lambda

These settings are read by `BootstrapConfiguration`, separately from the API.

| Variable | Purpose | Default or requirement |
| --- | --- | --- |
| `MASTER_CREDENTIALS_PARAMETER` | Parameter Store name for master credentials. | Required for bootstrap. |
| `SCHEMA_OWNER_CREDENTIALS_PARAMETER` | Parameter Store name for schema-owner credentials. | Required for bootstrap. |
| `VERIFY_TLS` | Enables database TLS protocol verification. | `true` |
| `CONNECT_TIMEOUT_SECONDS` | Connection and TLS probe timeout, in seconds. | `10` |

### Database migrator Lambda

These settings are read by `MigrationConfig`, separately from API startup
Flyway configuration.

| Variable | Purpose | Default or requirement |
| --- | --- | --- |
| `SNAPSHOT_BUCKET` | Bucket containing migration snapshots. | Required for the migrator. |
| `DB_CREDENTIALS_PARAMETER` | Parameter Store path for database credentials. | Required for the migrator. |
| `ALLOW_REPAIR` | Explicitly permits migration repair. | `false`; opt in only when repair is intended. |
| `LOCK_TIMEOUT` | Database lock wait timeout. | `10s`; accepts a positive integer followed by `ms` or `s`. |
| `MAX_BUNDLE_BYTES` | Maximum migration bundle size, in bytes. | `52428800` (50 MiB) |
| `MAX_BUNDLE_ENTRIES` | Maximum migration bundle entry count. | `1000` |

### Local Make and smoke-test helpers

| Variable | Purpose | Default |
| --- | --- | --- |
| `LOCAL_API_PORT` | Port for the Make-managed API and postcode checks. | `8080` |
| `LOCAL_API_TIMEOUT` | Managed API startup health-check timeout, in seconds. | `180` |
| `LOCAL_API_STARTUP_TIMEOUT_SECONDS` | Isolated smoke-test startup timeout, in seconds. | `90` |
| `LOCAL_API_HEALTH_POLL_INTERVAL_SECONDS` | Isolated smoke-test health poll interval, in seconds. | `2` |

`make start` selects the local profile and passes its port explicitly, so use
`make start LOCAL_API_PORT=8081` to choose another managed port. The isolated
smoke helper uses its own temporary database and OS-assigned port.

Make command inputs such as `POSTCODE`, `POSTCODES`, `CONFIRM`, `SQL`, `FILE`,
`MIN_COVERAGE`, `PR`, `PR_BRANCH` and `PR_BASE` are documented in
[COMMANDS.md](COMMANDS.md); they are not mandatory API environment settings.
Make sets `MAKE_JACOCO_AUTO=true` internally.

### SonarQube tooling

These settings are used only by the Sonar Make targets.

| Variable | Purpose | Default or requirement |
| --- | --- | --- |
| `SONAR_HOST_URL` | SonarQube server URL. | Make default: `https://sonarqube.companieshouse.gov.uk` |
| `SONAR_PROJECT_KEY` | SonarQube project identifier. | Make default: `uk.gov.companieshouse:address-lookup-api` |
| `SONAR_TOKEN` | SonarQube authentication token. | Required for Sonar targets; supply through the environment, not Make arguments. |

### Deployment and legacy names

The checked-in ECS configuration injects `PORT` and `LOGLEVEL`. The legacy
`ecs-image-build/docker_start.sh` sets `PORT=8080` itself and passes
`-Dserver.port` to Java; it does not honor an environment override for that
variable as written. The Spring configuration above uses `SERVER_PORT`.

`HUMAN_LOG` was previously listed as a deployment logging flag but is not
referenced by the checked-in API configuration; confirm the deployment's
logging integration before relying on it.

The legacy Elasticsearch setting `ADDRESS_LOOKUP_URL` is not used by the
current PostgreSQL-backed API.
