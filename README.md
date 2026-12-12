![CI](https://github.com/Rohanv007/ShadowBase/actions/workflows/ci.yml/badge.svg?branch=rohan)

# ShadowBase

ShadowBase is a Java and PostgreSQL sandbox for practicing online schema
migrations. It demonstrates how to evolve a busy table while keeping the
original table available to application reads and writes until a replacement
has been copied and verified.

## Why zero-downtime migrations?

A conventional schema change can lock a large table, block application
requests, or expose readers to a partially copied dataset. ShadowBase divides
the change into bounded stages: it checks whether cutover is safe, creates a
shadow table, synchronizes concurrent writes, copies existing rows in
keyset-paginated batches, verifies the result, and then performs a short
transactional rename. The old table is retained so an operator can restore it
if needed.

This is a learning and demonstration project, not a general-purpose migration
framework. PostgreSQL locking and DDL behavior determine the guarantees; test
all migration plans against a disposable database before using them elsewhere.

## Architecture

```mermaid
flowchart LR
    A[Preflight & Provisioning] --> B[PL/pgSQL Dual-Write Triggers]
    B --> C[Keyset-Paginated Throttled Backfill]
    C --> D[Checksum Verification & Atomic RENAME Cutover]
    D --> E[Retained _old_ table for rollback]
    B -. concurrent application writes .-> B
```

The four operational stages are:

1. **Preflight & Provisioning** — validate the supported `ALTER TABLE` subset,
   verify a single-column `id` primary key, detect long-running transactions
   and inspect inbound foreign keys, then create the shadow table.
2. **PL/pgSQL Dual-Write Triggers** — mirror inserts, updates and deletes from
   the live table to the shadow table while the application continues writing.
3. **Keyset-Paginated Throttled Backfill** — copy existing records by `id`
   batches. Adaptive batch sizing and pacing respond to observed batch latency.
4. **Checksum Verification & Atomic RENAME Cutover** — compare row counts and
   checksums, validate shadow indexes, and promote the verified table inside a
   transaction with a short lock timeout. The previous table is retained as
   `_old_<table>` for rollback.

```text
Application traffic
        |                         +-----------------------------+
        +------------------------>| Live table + dual-write hook |
                                  +---------------+-------------+
                                                  |
      +------------------+     +-----------------v----------------+
      | Preflight checks  |---->| Shadow table + keyset backfill   |
      +------------------+     +-----------------+----------------+
                                                  |
                                  +---------------v-------------+
                                  | Checksum -> atomic rename   |
                                  | live -> _old_; shadow -> live|
                                  +-----------------------------+
```

## Technology and layout

- Java 25, Maven, PostgreSQL 14 or newer
- JDBC using HikariCP; SLF4J logging
- No framework or test-library runtime required

The root [`pom.xml`](pom.xml) configures Java 25 and declares the PostgreSQL
JDBC driver, HikariCP, SLF4J, and the Maven exec plugin.

```text
src/main/java/com/shadowbase/
├── api/          Embedded REST control plane
├── audit/        Migration audit persistence
├── cli/          Interactive migration and rollback workflow
├── config/       PostgreSQL JDBC pool and settings
├── metrics/      Lifecycle metrics and JSON snapshots
├── migration/    Provisioning, triggers, backfill, throttling, cutover
├── model/        Immutable migration request
├── parser/       Supported ALTER TABLE parsing and validation
├── report/       JSON and Markdown migration reports
├── resilience/   Retry handling for transient PostgreSQL errors
├── validation/   Pre-migration primary-key, transaction and FK checks
└── verification/ Row counts and checksums
sql/init_schema.sql
src/test/java/com/shadowbase/FullLifecycleIntegrationTest.java
```

## Quickstart

### Prerequisites

- JDK 25
- Maven 3.9+
- PostgreSQL 14+ and the `psql` / `createdb` command-line tools

Create a disposable database and initialize the demonstration schema:

```powershell
createdb shadowbase
psql -d shadowbase -f sql/init_schema.sql
```

Configure the connection using environment variables (which take precedence
over properties), or create a local `src/main/resources/application.properties`
from `application.properties.example`. Set these keys when using the properties
file: `db.url`, `db.username`, and `db.password`; `migration.batch.size` is
optional and defaults to `1000`.

```powershell
$env:DB_URL = "jdbc:postgresql://localhost:5432/shadowbase"
$env:DB_USERNAME = "your_local_username"
$env:DB_PASSWORD = "your_local_password"
$env:MIGRATION_BATCH_SIZE = "1000"

mvn clean compile
```

Do not commit real database credentials. Use a disposable database: the
interactive full migration changes database objects and cutover renames tables.

### Default sandbox mode

With no command-line arguments in an interactive terminal, ShadowBase opens
the interactive CLI. Select **2. Run Full Zero-Downtime Migration** and enter
an example supported DDL statement:

```powershell
mvn compile exec:java
```

```sql
ALTER TABLE users ADD COLUMN phone VARCHAR(20)
```

To run a non-interactive migration without cutover (leaves the verified shadow
table ready for promotion), pass the statement as an argument:

```powershell
mvn compile exec:java -Dexec.args="--migrate ALTER TABLE users ADD COLUMN phone VARCHAR(20)"
```

An invocation with no arguments in a non-interactive process only performs the
database health check and exits. Use `--cli`, `--migrate`, or `--server` for an
explicit non-interactive action.

### Interactive CLI mode

Start the full migration and rollback menu explicitly:

```powershell
mvn compile exec:java -Dexec.args="--cli"
```

Menu option 1 validates DDL without running a migration; option 2 executes the
full migration with cutover; option 3 also generates concurrent write traffic;
option 4 rolls back the last cutover by restoring the archived table. The
previous live table is retained as `_old_<table>` and the displaced table is
preserved under `_failed_<table>` during rollback.

### Embedded REST API mode

Start the local HTTP control plane on its default port, or supply another port:

```powershell
mvn compile exec:java -Dexec.args="--server"
mvn compile exec:java -Dexec.args="--server 8081"
```

The server binds to `127.0.0.1`. It has no authentication; do not expose it
outside a trusted local machine.

| Method | Path | Purpose |
| --- | --- | --- |
| `GET` | `/health` | Process health |
| `POST` | `/migrations` | Run DDL through verification (without cutover) |
| `GET` | `/migrations/status` | Current or most recent migration state |
| `POST` | `/migrations/pause` | Pause backfill at a batch boundary |
| `POST` | `/migrations/resume` | Resume the active backfill |
| `GET` | `/metrics` | Current migration metrics |
| `GET` | `/api/health` | Database connectivity and service uptime |
| `GET` | `/api/metrics` | Migration phase and backfill/cutover metrics |
| `GET` | `/api/history` | Recent migration audit records |
| `POST` | `/api/validate` | Validate a UTF-8 `ALTER TABLE` statement |

`POST /migrations` and `POST /api/validate` accept the SQL statement as a
UTF-8 plain-text request body. Migration requests are serialized; a concurrent
request receives `409 Conflict`. Use the CLI to perform cutover and rollback.
Typed domain failures return `{"errorCode":"...","message":"..."}` JSON with
HTTP `400` for unsafe DDL, `409` for pre-flight or consistency blockers, and
`504` when PostgreSQL aborts a cutover after its lock timeout.

### Docker Compose sandbox

Start the application and its PostgreSQL 16 database with Docker Compose:

```powershell
docker compose up --build
```

Open the dashboard at <http://localhost:8080/>. Stop the sandbox with
`docker compose down`. The Compose database credentials are for local review
only; the unauthenticated control plane should not be exposed publicly.

## Tests and reports

The test sources are standalone Java harnesses. Compile all test sources with
Maven, then run the capstone lifecycle suite:

```powershell
mvn test-compile exec:java -Dexec.classpathScope=test "-Dexec.mainClass=com.shadowbase.FullLifecycleIntegrationTest"
```

The capstone harness verifies DDL parsing and rejection, preflight behavior
against a safe catalog fixture, retry of transient SQL errors, adaptive
backfill throttle response, lifecycle metrics and report export, plus
transactional rollback ordering and cross-schema rollback rejection. It does
not require a running PostgreSQL instance. The PostgreSQL-specific concurrent
migration harness is opt-in and does require configured database access:

```powershell
mvn test-compile exec:java -Dexec.classpathScope=test "-Dexec.mainClass=com.shadowbase.integration.PostgresConcurrentMigrationIntegrationTest"
```

Successful migration runs write timestamped JSON and Markdown reports under
`reports/`. Benchmark harnesses also use that directory; generated reports are
ignored by Git.

## Scope and known limitations

The parser currently supports `ADD COLUMN`, `DROP COLUMN`, `RENAME COLUMN`,
and `ALTER COLUMN ... TYPE` actions. Backfills require a single-column `id`
primary key and use keyset pagination. Inbound foreign keys block rename
cutovers until explicitly handled. Indexes are checked for validity before
cutover. Sequence synchronization is not implemented. PostgreSQL integration
tests and benchmark entry points require a configured PostgreSQL database and
should be run only against disposable data.
