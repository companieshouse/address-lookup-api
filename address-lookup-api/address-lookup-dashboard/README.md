# Address Lookup Dashboard

A separate Spring Boot application under `address-lookup-api/`, showing read-only NGD release information
from PostgreSQL. The landing page loads `GET /address-lookup-dashboard/api/overview`.
Use **Refresh data** to fetch a new snapshot. JavaScript is required.
It remains an independent Maven module and deployment; placing it inside the API
directory does not automatically share the API module's Java classes.

### OS Downloads metadata

The separate **OS published packages** section reads package IDs, version IDs,
publication timestamps, supply types and formats from the OS Downloads API.
It lists CSV publications in the selected rolling 30 or 90 days, newest first. These
are displayed 10 at a time. **Load more** reveals the next 10; **Load all**
shows every remaining version and includes the remaining count in its label.
Refreshing resets the list to the first 10. The browser receives only 10 versions
initially; each button requests another page or all remaining versions from the
server. The server reads the combined OS version list to filter and sort it before
returning the requested slice.
**Show less** returns the OS table to its first 10 rows. Previously fetched
rows are reused when expanding again, without duplicate requests.
The **History period** selector at the top reloads both OS publications and
recorded sync history, resetting OS pagination. A visible indicator identifies
the 90-day view. Current table metrics always show the latest recorded counts.
These
are upstream publications, not evidence that a local import completed.
OS date-only publication values are normalised to midnight UTC for filtering
and display; this is not an exact publication time. Timestamp values are also supported.
It does not download address files or modify ingestion records. Database
metrics and OS metadata load independently, so either can report its own errors.

Set a valid `OS_API_KEY` in your terminal before starting Maven or Docker Compose.
Compose passes it to the dashboard container. After changing it, recreate the
dashboard using the same Compose files you normally use (including the demo
override if applicable). Never commit the key or put it in browser URLs.
The key is sent server-side in the OS request header, not returned to the browser.
Without a key the page explicitly reports that OS Downloads is not configured.
The default package name is `Address Lookup Service Data v2`; override with
`DASHBOARD_OS_PACKAGE_NAME` if necessary. Compose passes this variable through too.
For the six-dataset package, set
`DASHBOARD_OS_PACKAGE_NAME='Address Lookup Service Complete'` before recreating
the dashboard.

The dashboard shows the latest recorded row count and applied date for each
enabled dataset, plus successfully applied releases in the selected rolling 30 or 90 days,
newest first. Dates are displayed in UTC. Current metrics include older releases
even when there are no updates in the history window. Counts are read from
release history, not calculated by scanning active address tables.

Expand an update to see its package/version identifiers and per-dataset recorded
row counts. Missing identifiers or counts are shown as **Not recorded**, not zero.
An empty history is distinct from a database failure, which shows an error and
allows retrying rather than displaying sample or stale data.

### Audit limitations

`os_data.release_history` supplies successful releases, modes, applied timestamps
and row counts. `os_stage.data_package_manifest` supplies package/version IDs when
a matching manifest is still available. `os_control.schema_contract` identifies
enabled datasets and their active table names.

The existing schema does not record per-table added/deleted/updated totals or
failed attempts and failure reasons. Those fields are explicitly marked
**Not recorded**; they are not inferred from net count changes. The displayed
completion time is the recorded `applied_at` timestamp, not a separately measured
end-of-transaction time. Retention of manifests/history must be managed by ingestion.

Diagnosis flags, authentication and ECS deployment are not yet
implemented. The previous browser-only diagnosis preview has been removed.

## Running locally

### Docker Desktop

With Docker Desktop running, build the executable JAR and start the dashboard
container from the repository root:

```bash
mvn -pl address-lookup-api/address-lookup-dashboard -am package
docker compose up -d --build dashboard
```

The `dashboard` and `postgres` containers appear together in Docker Desktop.
Open <http://localhost:8081/address-lookup-dashboard/>. Stop any dashboard already
running through Maven or your IDE first, since both use port `8081`.

The container connects to `postgres:5432` on the Compose network using local
development credentials; the browser connects to `localhost:8081`. The dashboard
port is bound only to the local machine. PostgreSQL must already have the current
migrations applied; starting this container does not migrate or seed the database.
The `dashboard` Compose profile keeps it out of ordinary database-only startup.

```bash
docker compose logs -f dashboard
docker compose stop dashboard
```

Re-run the build and startup commands after changing dashboard code. This is a
local development image, not the ECS deployment configuration.

The local image trusts the supplied `iboss-root-ca-certificate.cer` corporate proxy CA
in both its Linux and Java trust stores, so OS Downloads HTTPS requests can pass
through the corporate proxy with certificate verification enabled. This is a
public CA certificate, not a private key. Replace it with an approved replacement
and rebuild the image when your organisation rotates the certificate. This trust
configuration is for the local development image, not a production requirement.

### Optional local demo history

For real downloaded data, use the
[local FULL import workflow](../../database/README.md#local-full-import) instead.
It imports all six primary datasets and records a release only after successful
validation and promotion.

Keep illustrative audit records separate from real ingestion. With the migrated
`address_lookup` database available and no active connections to it, create a
local demo copy once:

```bash
docker compose exec -T postgres createdb -U postgres -T address_lookup address_lookup_dashboard_demo
docker compose exec -T postgres psql -X -U postgres -d address_lookup_dashboard_demo < address-lookup-api/address-lookup-dashboard/demo/seed.sql
```

The seed refuses to run against any other database or alongside real release
records. It creates six clearly identified demo releases (one initial update and
five change updates), with relative timestamps, package/version IDs and recorded
row counts. It does not import address rows or invent unavailable change totals
and failure records. Re-running it refreshes dates without duplicating releases.

Build the JAR, then start the dashboard using the demo database override:

```bash
mvn -pl address-lookup-api/address-lookup-dashboard -am package
docker compose -f compose.yaml -f address-lookup-api/address-lookup-dashboard/compose.demo.yaml up -d --build dashboard
```

A visible **Demo data only** notice identifies the illustrative history.
To reconnect to the normal database, use `docker compose up -d dashboard`
without the override. Never use the demo database for real ingestion.

### Maven or IDE

You need Java 25+, Maven and a PostgreSQL database with this repository's current
migrations already applied. The dashboard does not run migrations, seed data or
start Docker. Existing local seed rows alone do not create release history, so
their counts will show **Not recorded** until an audited release is applied.

The `local` profile uses the same development database defaults as the API:
`localhost:5433/address_lookup`, with the local Compose credentials. Start the
existing database from the repository root with `make db-start`. Apply migrations
using the existing API/database workflow if this is a fresh database.

From the repository root, start the dashboard:

```bash
mvn -pl address-lookup-api/address-lookup-dashboard spring-boot:run -Dspring-boot.run.profiles=local
```

Alternatively, from the `address-lookup-api/address-lookup-dashboard/` directory:

```bash
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

The local defaults can be overridden using `SPRING_DATASOURCE_URL`,
`SPRING_DATASOURCE_USERNAME` and `SPRING_DATASOURCE_PASSWORD`, just like the API.
Do not use the `local` profile in deployed environments.

### Connecting to another environment

Without the `local` profile there are no default database credentials or URL.
Set the standard Spring datasource environment variables before starting:

```bash
export SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5433/address_lookup
export SPRING_DATASOURCE_USERNAME=address_lookup_dashboard
read -r -s SPRING_DATASOURCE_PASSWORD
export SPRING_DATASOURCE_PASSWORD
```

Use a dedicated read-only database role outside local development, provisioned
by the database administrator, with `CONNECT` on the database, `USAGE` on
`os_control`, `os_data`, `os_stage`, and `SELECT` on
`os_control.schema_contract`, `os_data.release_history` and
`os_stage.data_package_manifest`. The connection pool and snapshot transactions
also request read-only access. No access to active address rows is required.

Do not expose the dashboard publicly: application authentication has not yet been
added. Connection/query failures return HTTP 503 with a generic message, with
technical details logged server-side. The health endpoint includes database health.

From the repository root, start the application:

```bash
mvn -pl address-lookup-api/address-lookup-dashboard spring-boot:run
```

Alternatively, from the `address-lookup-api/address-lookup-dashboard/` directory:

```bash
mvn spring-boot:run
```

Open <http://localhost:8081/address-lookup-dashboard/> in your browser.
The health endpoint is
<http://localhost:8081/address-lookup-dashboard/healthcheck>.

Stop the application with `Ctrl+C`.

The default port is `8081`, separate from the API's default `8080`. To use
another port, run from the repository root:

```bash
SERVER_PORT=8082 mvn -pl address-lookup-api/address-lookup-dashboard spring-boot:run -Dspring-boot.run.profiles=local
```

The dashboard will then be available at
<http://localhost:8082/address-lookup-dashboard/>.

## Building an executable JAR

From the repository root (Docker must be running for isolated PostgreSQL tests):

```bash
mvn -pl address-lookup-api/address-lookup-dashboard -am package
java -jar address-lookup-api/address-lookup-dashboard/target/address-lookup-dashboard-unversioned.jar --spring.profiles.active=local
```

## Running tests

From the repository root, run application and endpoint tests without Docker:

```bash
mvn -pl address-lookup-api/address-lookup-dashboard -am test
```

Include the isolated PostgreSQL integration tests (Docker required):

```bash
mvn -pl address-lookup-api/address-lookup-dashboard -am verify
```

Browser rendering logic has dependency-free tests using Node.js:

```bash
node --test address-lookup-api/address-lookup-dashboard/src/test/js/dashboard.test.cjs
```
