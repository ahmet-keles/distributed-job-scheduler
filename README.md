# Distributed Job Scheduler

[![CI](https://github.com/ahmet-keles/distributed-job-scheduler/actions/workflows/ci.yml/badge.svg)](https://github.com/ahmet-keles/distributed-job-scheduler/actions/workflows/ci.yml)

A distributed job scheduling platform built with Java 21, Spring Boot, and
PostgreSQL. Jobs are submitted over a REST API, persisted durably, and
executed by competing worker processes that coordinate purely through
database row locking — no message broker, no coordination service, and no
single point of failure in the execution path.

**Milestone 1**: the durable core — API, persistence, claiming, leases,
retries, execution history, crash recovery.
**Milestone 2**: job priority and recurring cron schedules, built on the
same coordination model — a schedule only materializes ordinary jobs.

## What it does

- **REST API** to create, inspect, list, cancel, and redrive jobs
- **Immediate and delayed jobs** — run now, after a delay, or at an instant
- **Job priority** — higher-priority due jobs are claimed first; priority
  never preempts a running job and never makes a future job due early
- **Recurring schedules** — Spring 6-field cron, evaluated in UTC; every
  occurrence is materialized as an ordinary, independently recorded job
- **Competing workers**: any number of app instances poll for due jobs and
  claim them with `SELECT … FOR UPDATE SKIP LOCKED` — at most one claim is
  current at any time, claimers never block each other, and stale completions
  are fenced out (see the failure model for the one overlap the lease model
  allows)
- **Leases + heartbeats**: a claim is a lease, renewed while the worker is
  alive; a reaper returns expired leases to the queue, so a crashed or
  partitioned worker's jobs are re-executed instead of stuck
- **Bounded retries** with deterministic exponential backoff; exhausted jobs
  enter the dead-letter queue with the last error preserved and can be
  redriven manually
- **Per-job execution timeout** — optionally interrupt an overlong handler
  and record the attempt as failed through the standard retry policy
- **Execution history**: one immutable attempt row per execution, including
  attempts written off as `ABANDONED` by crash recovery and `CANCELLED` by
  a user request
- **WebSocket progress**: clients subscribe to one job and receive its
  persisted state immediately and whenever that state changes
- **Job states**: `PENDING → RUNNING → SUCCEEDED | FAILED`, plus `CANCELLED`
  for pending jobs cancelled immediately or running jobs stopped cooperatively

## Architecture

```mermaid
flowchart LR
    Client([Client]) -->|REST /api/jobs| API

    subgraph app [Scheduler instance × N]
        API[Job + Schedule API]
        Dispatcher[Schedule dispatcher]
        Poller[Worker poller]
        Pool[Handler pool]
        HB[Heartbeat]
        Reaper[Lease reaper]
    end

    API -->|insert / cancel / pause| DB[(PostgreSQL)]
    Dispatcher -->|materialize due occurrences: SKIP LOCKED| DB
    Poller -->|claim: FOR UPDATE SKIP LOCKED| DB
    Poller --> Pool
    Pool -->|record outcome| DB
    HB -->|extend leases| DB
    Reaper -->|requeue expired leases| DB
```

Every box inside the instance runs in **each** deployed instance; instances
are identical and stateless, and PostgreSQL is the only shared state. Any
instance's reaper can recover any other instance's abandoned jobs.

### Execution model

1. **Claim** — one short transaction locks up to N due `PENDING` rows
   (`FOR UPDATE SKIP LOCKED`), **highest priority first, oldest first within
   a priority**, flips each to `RUNNING` with the worker's id and a lease
   deadline, and opens an attempt-history row. `SKIP LOCKED` partitions due
   jobs between concurrent workers without blocking, exactly as before —
   priority only changes the ORDER BY.
2. **Execute** — the job's handler (resolved by `type`) runs on a dedicated
   thread pool, strictly outside any transaction, so slow work never pins
   locks or connections. The poller claims only as many jobs as it has free
   handler threads. The poll interval is the idle cadence: after a poll that
   fills its claim target the worker claims again as soon as a handler slot
   is free, and falls back to the timer once a poll comes back short.
3. **Complete** — a second short transaction re-locks the row and records
   `SUCCEEDED`, or `FAILED` with the retry policy applied: back to `PENDING`
   at `now + initial·multiplier^(n−1)` (capped) while attempts remain,
   terminal `FAILED` once exhausted and marked for the dead-letter queue.
   An optional per-job `timeoutSeconds` interrupts an overlong handler and
   records a failed attempt through this same retry path. Handlers should
   respond to interruption; a handler that ignores it may continue running,
   while the attempt-number fence prevents its late result changing job state.
4. **Heartbeat** — while jobs run, the worker extends the lease of every
   attempt it is still running, if that lease is still live, on a
   schedule that startup validation forces to be shorter than the lease. An
   already-expired lease is never extended — it belongs to the reaper.
5. **Reap** — a sweeper on every instance locks `RUNNING` rows whose lease
   deadline passed, closes their open attempt as `ABANDONED`, and requeues or
   fails the job exactly like an ordinary failure.

### Data model

| Table | Purpose |
|---|---|
| `jobs` | Current state: status, schedule, priority, attempts/max, optional timeout, claim owner + lease, cancellation request, last error, dead-letter timestamp, and (for materialized firings) the source schedule + nominal occurrence. CHECK constraints enforce the status/claim invariant at the schema level. |
| `job_attempts` | Append-only history: one row per started attempt with worker, timestamps, outcome (`SUCCEEDED`/`FAILED`/`ABANDONED`/`CANCELLED`), and error. `UNIQUE (job_id, attempt_number)`. |
| `schedules` | Recurring definitions: cron (UTC), job template (type, payload, priority, max attempts), enabled flag, and `next_run_at`. A schedule never executes anything itself. |

Schema is managed by Flyway (`src/main/resources/db/migration`); Hibernate
runs in `validate` mode only.

### Recurring schedules

A schedule is a template plus a UTC-evaluated Spring 6-field cron expression
(`second minute hour day month weekday`). A dispatcher on every instance
sweeps due schedules (locked with `SKIP LOCKED`, so concurrent dispatchers
partition the work) and, per due schedule, **inserts exactly one ordinary
job and advances `next_run_at` in the same transaction**. From that point
the firing is indistinguishable from a directly-submitted job: it is
claimed, leased, retried, cancelled, and recorded independently, and carries
its source schedule and nominal occurrence (`scheduled_for`) for lineage. A
unique `(schedule_id, scheduled_for)` index is the schema-level backstop
against double-materialization.

The deliberate semantics:

- **Misfires collapse.** On firing, `next_run_at` advances to the first
  occurrence strictly after *now*. Occurrences missed while no dispatcher
  ran produce one catch-up firing, never a burst.
- **Resume skips, never catches up.** Resuming a paused schedule recomputes
  `next_run_at` from now; the paused period fires nothing.
- **Overlap is allowed.** Firings are independent jobs; a slow execution
  does not delay or block the next occurrence. Handlers are already required
  to be idempotent under the at-least-once model.
- **Pause stops future firings only.** Already-materialized pending jobs
  remain individually cancellable through the job API.

## Failure model

Execution is **at-least-once**. The design makes every crash window explicit:

| Failure | Outcome |
|---|---|
| Worker crashes **before the claim commits** | Nothing happened: the job is still `PENDING`, the locks die with the connection. |
| Worker crashes **after claiming, before/during execution** | The job stays `RUNNING` until its lease deadline passes; the reaper then closes the attempt as `ABANDONED` and requeues (or fails and dead-letters) it. The handler may or may not have run — this is the at-least-once window. |
| Worker crashes **after execution, before recording the outcome** | Same as above: the verdict is lost, the lease expires, the job is re-executed. Handlers must be idempotent or tolerate duplicate execution. |
| Worker stays alive but **cannot save an outcome** | The heartbeat renews only attempts still running, so this lease runs out and the reaper recovers the job as above. The handler may run again. |
| Worker is **paused/partitioned past its lease** (a "zombie") | The reaper reclaims the job; a late heartbeat cannot resurrect the expired lease. When the zombie wakes and reports its stale verdict, the fence rejects it: a completion is applied only when it matches both the claim's worker **and** its attempt number, so a stale attempt can never write the current one's state — even when the same worker process holds the replacement claim. Note the zombie's **handler may still be executing** while the replacement attempt runs: the database state has one owner, handler execution can overlap. |
| **Server clocks disagree** | Leases, due checks and retry times all use PostgreSQL's clock, so a server with a wrong clock cannot take a healthy worker's job. Job creation, redrive and cron times still use the server's clock, so a wrong clock there can start a job early or late. |
| Handler **throws** | The attempt is recorded `FAILED`; the job retries with exponential backoff until `max_attempts`, then goes terminal `FAILED` in the dead-letter queue with the error preserved. |
| **Cancel races a claim** | The transactions serialize on the row lock. If cancel wins, the claim never sees the job; if claim wins, cancel records a request that the worker handles cooperatively. |
| **Cancel a running job** | The API sets a durable request. The owning worker polls it, interrupts the handler, and closes the attempt as `CANCELLED`; handlers should respond to interruption. If the worker lease expires first, the reaper records the attempt as cancelled. |
| **Database is down** | The API and workers fail their operations; nothing is lost or duplicated because every transition is a single ACID transaction. Work resumes when the database does. |

Two invariants carry all of this:

1. Every state transition happens in one transaction over a row the
   transaction holds locked.
2. A completion is applied only when it matches both the claim's worker id
   and its current attempt number — the attempt number is a fencing token,
   so a stale attempt has zero effect on job state or attempt history.

What the invariants do **not** provide: exactly-once handler execution.
`SKIP LOCKED` guarantees only one *claim* is current at a time, but after a
lease is lost the old handler may still be running while the replacement
attempt executes — duplicate and even overlapping handler execution is
possible. Handlers that perform external side effects must be idempotent or
carry their own fencing/idempotency mechanism (e.g. an idempotency key
derived from the job id and attempt number).

## API

```bash
# Run now
curl -X POST localhost:8080/api/jobs \
  -H 'Content-Type: application/json' \
  -d '{"type": "noop", "payload": "{\"anything\": true}"}'

# Run in 10 minutes (or use "scheduledAt": "2026-01-01T09:00:00Z")
curl -X POST localhost:8080/api/jobs \
  -H 'Content-Type: application/json' \
  -d '{"type": "sleep", "payload": "{\"millis\": 2500}", "delaySeconds": 600}'

# Bounded retries (default 3, max 20)
curl -X POST localhost:8080/api/jobs \
  -H 'Content-Type: application/json' \
  -d '{"type": "always-fail", "maxAttempts": 5}'

# Optional per-attempt timeout (1–86400 seconds); omitted means unlimited
curl -X POST localhost:8080/api/jobs \
  -H 'Content-Type: application/json' \
  -d '{"type": "sleep", "payload": "{\"millis\": 30000}", "timeoutSeconds": 10}'

# Priority: higher runs first among due jobs (-100..100, default 0)
curl -X POST localhost:8080/api/jobs \
  -H 'Content-Type: application/json' \
  -d '{"type": "noop", "priority": 50}'

# Recurring schedule: every day at 03:00 UTC (Spring 6-field cron)
curl -X POST localhost:8080/api/schedules \
  -H 'Content-Type: application/json' \
  -d '{"name": "nightly-cleanup", "type": "noop", "cron": "0 0 3 * * *",
       "priority": 5, "maxAttempts": 2}'

# Inspect a schedule (recent materialized jobs included), list, pause, resume
curl localhost:8080/api/schedules/{id}
curl 'localhost:8080/api/schedules?limit=20'
curl -X POST localhost:8080/api/schedules/{id}/pause
curl -X POST localhost:8080/api/schedules/{id}/resume

# Inspect one job, attempt history included
curl localhost:8080/api/jobs/{id}

# List, newest first; optional status filter and limit
curl 'localhost:8080/api/jobs?status=FAILED&limit=20'

# List count by status, empty status shows up
curl localhost:8080/api/jobs/stats

# Inspect exhausted jobs waiting in the dead-letter queue
curl 'localhost:8080/api/jobs/dead-letter?limit=50'

# Redrive an exhausted job; attempt history and attempt numbers are preserved
curl -X POST localhost:8080/api/jobs/{id}/redrive

# Cancel a PENDING job immediately, or request cancellation of a RUNNING job.
# A running response stays RUNNING with cancelRequested=true until the worker
# stops the handler and records the attempt as CANCELLED. Terminal -> 409.
curl -X POST localhost:8080/api/jobs/{id}/cancel
```

### WebSocket progress

Connect to `ws://localhost:8080/ws/jobs/{id}` to receive a JSON
`job.progress` snapshot immediately and again whenever the persisted job
state changes. Each event includes the job ID, state, attempt counts,
`cancelRequested`, last error, and update time. The broadcaster polls the
database every 250 ms by default, so it also observes changes made by another
scheduler instance. Override this interval with
`app.progress.broadcast-interval-ms`.

```javascript
const updates = new WebSocket(`ws://localhost:8080/ws/jobs/${jobId}`);
updates.onmessage = event => console.log(JSON.parse(event.data));
```

Redriving a dead-lettered job makes it due immediately and grants it a fresh
retry budget equal to its configured `maxAttempts`. The overall attempt count
and immutable attempt history remain monotonic; jobs that exhaust the new
budget return to the dead-letter queue. A job outside that queue returns
`409 Conflict` from the redrive endpoint.

Built-in job types: `noop` (succeeds), `sleep` (`{"millis": n}`),
`always-fail` (exercises the retry path). Add your own by implementing
`JobHandler` as a Spring bean; duplicate types fail startup.

## Running locally

Requirements: Docker; Java 21 only if you run the app on the host.

```bash
cp .env.example .env            # set POSTGRES_PASSWORD
docker compose up -d --build --wait   # PostgreSQL + the scheduler
curl localhost:8080/actuator/health
```

To develop on the host instead:

```bash
docker compose up -d postgres
set -a; source .env; set +a
./mvnw spring-boot:run
```

Worker behaviour (poll interval, batch size, concurrency, lease duration,
heartbeat/reaper cadence, retry backoff) is configured under `app.worker.*`
in `application.properties`; every bound is validated at startup, and
`app.worker.enabled=false` turns an instance into an API-only node.

## Tests

```bash
./mvnw test        # Docker must be running
```

- **Unit**: state-machine transitions, ownership guards, retry backoff
  arithmetic, handler registry.
- **Integration (Testcontainers, real PostgreSQL)**: the API surface;
  claim semantics including two workers claiming concurrently with proven
  disjoint results; priority ordering under concurrency; retry-to-terminal
  with full history; lease expiry, crash recovery, and the stale-attempt
  fence; heartbeats; schedule dispatch — exactly-once materialization under
  concurrent dispatchers, misfire collapse, pause/resume, and the
  double-materialization backstop.
- **End-to-end**: the scheduled loop enabled for real — submit through the
  service, watch the poller claim, execute, retry, and complete.

CI (`.github/workflows/ci.yml`) runs `scripts/check.sh` on every push and
pull request to `main`, with a fail-fast Docker preflight and retried image
pre-pulls.

## Load test

The k6 script queues 500 no-op jobs, then uses 20 virtual users to poll their
status until completion. It reports completed-job throughput through the
`jobs_completed` counter rate and p95 claim latency through
`claim_latency_ms`; claim latency is measured from `createdAt` to the first
attempt's `startedAt`. The Compose `load-test` profile adds three worker
replicas alongside the scheduler instance (four worker processes total).

Requires Docker; the pinned k6 image supplies the load generator. From the
repository root, set `POSTGRES_PASSWORD` in your local ignored `.env` as described under
[Running locally](#running-locally), then run:

```bash
docker compose -p scheduler-load --profile load-test up -d --build --wait --scale load-worker=3
docker run --rm \
  -v "$PWD/load-test:/scripts:ro" \
  -e BASE_URL=http://host.docker.internal:8080 \
  -e VUS=20 -e ITERATIONS_PER_VU=25 \
  grafana/k6:0.57.0 run /scripts/scheduler.js
docker compose -p scheduler-load --profile load-test down -v
```

Use a disposable local-only database password for this test stack; do not
reuse a real credential. Tune `VUS`, `ITERATIONS_PER_VU`, and
`MAX_WAIT_SECONDS` to change the load. Record the k6 `jobs_completed` rate
and `claim_latency_ms` p95 together with the machine and worker count when
comparing runs.

Recorded local result (2026-10-28; Docker Desktop allocated 8 CPUs and
7.65 GiB memory; 4 worker processes, 4 handler threads each, 1-second poll
interval, 20 virtual users, 500 no-op jobs):

| Completed-job throughput | p95 claim latency | Outcome |
|---:|---:|---|
| 15.79 jobs/s | 28.76 s | 500 succeeded; 0 failed |

Recorded local results (2026-12-07; Apple M2, 8 cores, 16 GB; Docker Desktop
allocated 8 CPUs and 7.65 GiB memory; same settings as above: 4 worker
processes, 4 handler threads each, 1-second idle poll interval, batch size
5, 20 virtual users, 500 no-op jobs; fresh stack per run; Chrome and Spotify
were running on the host):

| Run | Code | Completed-job throughput | p95 claim latency | Outcome |
|---|---|---:|---:|---|
| Baseline re-run | timer-only polling (`main`) | 15.68 jobs/s | 28.69 s | 500 succeeded; 0 failed |
| After, run 1 | backlog polling | 188.33 jobs/s | 577 ms | 500 succeeded; 0 failed |
| After, run 2 | backlog polling | 180.79 jobs/s | 982 ms | 500 succeeded; 0 failed |

The "after" rows are no longer a worker ceiling. Each k6 run finished in
about 2.7 s, of which roughly 2 s is the script submitting its 500 jobs one
at a time, so the workers now keep pace with submission and the reported
rate is bounded by the benchmark itself.

This is a local baseline for the no-op handler under a queued burst, not a
production capacity guarantee. Results depend on the host, Docker allocation,
and worker configuration.

## Project layout

```
src/main/java/com/ahmetkeles/jobscheduler/
├── api/        REST controller, request/response types, error mapping
├── domain/     Job + JobAttempt aggregates: every legal state transition
├── repository/ Spring Data JPA + the locking queries (SKIP LOCKED)
├── service/    API-facing operations (create/get/list/cancel)
└── worker/     Claim service, poller, schedule dispatcher, handler
                registry + built-ins, heartbeat, lease reaper, retry policy
```

## Roadmap

Delivered so far: the durable core (milestone 1), then priority and
recurring cron schedules (milestone 2). The repository includes a single-EC2
AWS Terraform deployment template in [`deploy/aws`](deploy/aws/README.md).
It is a small demo setup without high availability, automated database
backups, or API authentication.
Deliberately still out: job dependency graphs, a queue/broker (RabbitMQ),
distributed caching (Redis), dashboards, and richer observability.
