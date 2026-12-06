# ShadowBase

ShadowBase is a Java/PostgreSQL demonstration of a zero-downtime schema
migration. It keeps the live table available while preparing a replacement,
synchronizing writes, copying existing rows, validating the result, and
promoting the new table.

## Four-stage migration pipeline

```text
Application traffic
       |
       v
[1. Provision shadow table] -> [2. Dual-write live changes]
                                         |
                                         v
                         [3. Keyset-paginated backfill]
                                         |
                                         v
                         [4. Verify -> atomic cutover]
                                         |
                      live table retained as _old_<table>
```

The cutover uses a short transaction with PostgreSQL table locks. The former
live table is retained for rollback. Locking behavior and guarantees are
database-specific; this project targets PostgreSQL.

Before provisioning a shadow table, the migration service verifies the live
table has a single-column `id` primary key and checks for active transactions
older than 10 seconds. Long-running transactions block migration. Inbound
foreign keys are reported as warnings for migrations without cutover and block
rename cutovers until those dependencies are handled.

## Technology

- Java 25
- PostgreSQL 14 or newer
- JDBC with HikariCP connection pooling
- Maven
- SLF4J logging

Database settings are read from `DB_URL`, `DB_USERNAME`, and `DB_PASSWORD`
environment variables, or from `src/main/resources/application.properties`.
Environment variables take precedence. The committed
`application.properties.example` contains placeholders only; never commit
actual credentials. The default JDBC URL is
`jdbc:postgresql://localhost:5432/shadowbase`.

## Project layout

```text
src/main/java/com/shadowbase/
├── config/       # PostgreSQL JDBC pool and settings
├── api/          # Embedded REST control-plane endpoints
├── metrics/      # Migration phases, thread-safe metrics, and JSON export
├── model/        # Immutable migration request
├── parser/       # Supported ALTER TABLE parsing and validation
├── migration/    # Provisioning, triggers, backfill, indexes, throttle, cutover
├── validation/   # Pre-migration primary-key, transaction, and FK safety checks
├── verification/ # Row counts and checksums before promotion
├── simulation/  # Concurrent write workload for demonstrations
├── cli/          # Interactive migration and rollback workflow
├── MigrationHttpServer.java
└── ShadowBaseApplication.java
sql/
└── init_schema.sql
src/test/java/    # Unit-style tests and opt-in PostgreSQL harnesses
```

### Progress by project week

- **Week 1 — Foundation:** database configuration, schema setup, DDL parser,
  migration request model, lifecycle metrics, and application entry point.
- **Week 2 — Online migration stages:** shadow-table provisioning, PostgreSQL
  dual-write triggers, throttled keyset backfill, and consistency verification.
- **Week 3 — Operations and cutover:** index validation, transactional
  promotion and rollback, interactive CLI, localhost HTTP entry point, traffic
  simulation, and PostgreSQL integration/benchmark harnesses.
- **Week 4 — Control plane and validation:** HTTP migration status and
  pause/resume controls, JSON metrics export, concurrent PostgreSQL stress
  coverage, and operator documentation.

## Quick start and live demo

Prerequisites: Java 25+, Maven, and PostgreSQL 14+. In PowerShell, create a
fresh database and apply the included baseline schema:

```powershell
createdb shadowbase
psql -d shadowbase -f sql/init_schema.sql
$env:DB_URL = "jdbc:postgresql://localhost:5432/shadowbase"
$env:DB_USERNAME = "your_local_username"
$env:DB_PASSWORD = "your_local_password"
mvn compile
```

Start the interactive CLI:

```powershell
mvn compile exec:java -Dexec.args="--cli"
```

Choose **2. Run Full Zero-Downtime Migration** and enter this example DDL:

```sql
ALTER TABLE users ADD COLUMN phone VARCHAR(20)
```

The CLI provisions `_shadow_users`, installs dual-write triggers, backfills
rows in keyset-paginated batches, verifies row counts and checksums, and
atomically promotes the verified table. During a live demo, use another
database client to insert or update `users` while the migration runs to observe
trigger synchronization. The previous table is kept as `_old_users`; option 4
can restore it if rollback is needed. This demo modifies and renames database
tables, so use a disposable database.

For compile-only validation:

```powershell
mvn clean compile
```

For the non-cutover pipeline command:

```powershell
mvn compile exec:java -Dexec.args="--migrate ALTER TABLE users ADD COLUMN phone VARCHAR(20)"
```

Successful `--migrate` and `--simulate` runs write timestamped JSON and Markdown
benchmark reports to `reports/`. The Markdown report includes preflight warnings
and blocking issues; generated reports are ignored by Git.

Other entry points include `--simulate <writesPerSecond> <workerCount> "<ALTER
TABLE ...>"` for concurrent writes and `--server [port]` for the HTTP API,
bound to `127.0.0.1`. The server provides:

| Method | Path | Purpose |
| --- | --- | --- |
| `GET` | `/health` | Process health |
| `POST` | `/migrations` | Run one DDL migration through verification |
| `GET` | `/migrations/status` | Current or most recent migration state |
| `POST` | `/migrations/pause` | Pause the active backfill at a batch boundary |
| `POST` | `/migrations/resume` | Resume the active backfill |
| `GET` | `/metrics` | JSON snapshot of phase, throughput, row/batch counts, write outcomes, and cutover timing |
| `GET` | `/api/health` | Database connectivity and service uptime |
| `GET` | `/api/metrics` | Current migration phase, backfilled rows, batches, and cutover lock time |
| `GET` | `/api/history` | Recent migration audit records |
| `POST` | `/api/validate` | Validate a UTF-8 `ALTER TABLE` statement and return parsed metadata |

`POST /migrations` accepts a UTF-8 `ALTER TABLE` statement as plain text.
`POST /api/validate` accepts the same plain-text SQL payload.
Migration requests are serialized; a second concurrent request receives
`409 Conflict`. Pause and resume are only available while a migration is
active. Metrics remain available after completion until the next migration
starts. The endpoint remains bound to loopback and has no authentication, so do
not expose it beyond a trusted local machine. HTTP migrations stop after
verification and do not cut over; use the CLI for promotion and rollback.

## Concurrent stress validation

The opt-in PostgreSQL integration harness runs concurrent readers and
INSERT/UPDATE/DELETE writers while a 30,000-row migration is in progress. It
asserts that all 2,247 expected writes affected exactly one row, then checks
the resulting data consistency. Configure the database environment variables
described above and run:

```powershell
mvn test-compile exec:java -Dexec.classpathScope=test "-Dexec.mainClass=com.shadowbase.integration.PostgresConcurrentMigrationIntegrationTest"
```

The harness uses a uniquely named temporary table and removes it when finished.
The HTTP control plane, metrics JSON, and pause/resume flow are covered by the
local `MigrationHttpServerTest` test harness.

## Scope and known limitations

The parser currently supports `ADD COLUMN`, `DROP COLUMN`, `RENAME COLUMN`, and
`ALTER COLUMN ... TYPE` actions. Backfills are keyset-paginated and adapt batch
size and pacing to execution latency. Indexes are checked for validity before
cutover. Sequence synchronization is not implemented. PostgreSQL integration
tests and benchmark entry points require a configured PostgreSQL database and
are opt-in.
