# Kit Desk

[![CI](https://github.com/ApeGoat/KitDesk-SOEN387/actions/workflows/ci.yml/badge.svg)](https://github.com/ApeGoat/KitDesk-SOEN387/actions/workflows/ci.yml)

**Company:** Kit Desk · **Founder:** Sammy Mohellebi · SOEN 387, Fall 2026

Kit Desk is a back-end booking service for a campus camera and sound gear desk. The student web portal, the staff check-out tablet and partner systems (for example a course site reserving kit for an assignment) all call the same API to reserve **specific units** (e.g. `CAM-R5-03`) for a date range, without ever double-booking one.

## Features

Everything below works. Of the email types in the contract, the confirmation and cancellation emails are sent today; the reminders are not.

- Browse categories, models and individual units, optionally only the units free for given dates
- Book a specific unit for up to 10 days
- Per-student limits per category on the same days: 1 camera, 2 lenses, 1 light, 2 sound (a camera for week 1 and another for week 3 is fine)
- Gear that hasn't been returned keeps its unit busy, even past its end date
- Cancel any time before pickup; an unclaimed booking expires after its end date
- Early pickup if the unit is back and nobody is booked in between (the booking still covers at most 10 days)
- Late-return failsafe: a booking whose unit is overdue moves to an identical free unit
- Overdue gear blocks new bookings and pickups
- Staff confirm pickups and returns
- Login with JWT; students only ever see their own reservations
- Idempotency keys on booking, cancel, pickup and return, so a retried request never applies twice
- No double-booking under concurrent requests (row locks in the service + a database rule)
- Structured JSON logs; every line for a request carries its correlation id
- A test front end at `/app/`
- Confirmation and cancellation emails via Resend, queued in an outbox in the same transaction as the booking and sent by a background worker, with retries and backoff; emails that fail for good wait in a staff list to be retried

## Tech stack

Java 21 · Spring Boot 3.5 · PostgreSQL 16 · Flyway · JPA/Hibernate · JWT (HS256, jjwt) + bcrypt · springdoc (Swagger UI) · Docker Compose · JUnit 5 + Testcontainers

## The contract

The API contract is [`src/main/resources/static/openapi.yaml`](src/main/resources/static/openapi.yaml) (OpenAPI 3.1). It is the source of truth: the code is built to match it, and Swagger UI displays this file rather than a generated one.

## Project layout

```
src/main/java/com/kitdesk/
  api/          Interface layer: controllers, request parsing, error handling. No rules.
  config/       Cross-cutting setup: correlation IDs, the token check, login tokens, clock, scheduling
  service/      Use cases, rules across many records, access rules, transactions and lock order, idempotency, scheduled jobs
  domain/       Entities and the rules about one record's own data (10-day window, availability, status changes)
  repository/   Database access: queries, row locks, version checks
  integration/  Calls to services we don't own: Resend (email). Used only by the outbox worker
src/main/resources/
  application.yml          Settings, all overridable by environment variables
  static/openapi.yaml      The API contract
  db/migration/            Flyway migrations, run in order on startup
```

## Running it

You need Docker. Nothing else has to be installed.

```bash
cp .env.example .env        # then set the password and JWT_SECRET in .env
docker compose up --build
```

- API: http://localhost:8080
- Test front end: http://localhost:8080/app/
- Swagger UI (shows the contract): http://localhost:8080/swagger-ui.html
- Contract file: http://localhost:8080/openapi.yaml
- Health: http://localhost:8080/health/live and http://localhost:8080/health/ready

The database is stored in a Docker volume, so data survives restarts. To start from a clean database: `docker compose down -v`.

### Running without Docker for the app

Start only the database with `docker compose up -d db`, then run `JWT_SECRET=<32+ characters> ./mvnw spring-boot:run`.

### Tests

```bash
./mvnw test
```

Tests start their own throwaway PostgreSQL 16 container, so Docker must be running. They include HTTP tests of every endpoint and the race tests: 50 students booking one unit at once (exactly one wins), and one student sending 5 lens bookings at once (gets 2). Both run once with the app's locks and once with the locks swapped out inside the test, to show what the database still guarantees on its own. Every HTTP test also checks its responses (and any request the service accepted) against `openapi.yaml`, so the suite doubles as the contract conformance check.

## Configuration

| Variable | Meaning | Default (local only) |
|---|---|---|
| `DB_URL` | JDBC URL of the database | `jdbc:postgresql://localhost:5432/kitdesk` |
| `DB_USER` | Database user | `kitdesk` |
| `DB_PASSWORD` | Database password | `kitdesk` |
| `JWT_SECRET` | Signs login tokens. At least 32 characters; the app won't start without it | none (required) |
| `KITDESK_TIMEZONE` | Time zone that decides what "today" is for booking rules | `America/Toronto` |
| `PORT` | HTTP port | `8080` |
| `LOG_FORMAT` | Log format: `ecs` = one JSON object per line. Empty = plain text (easier to read live) | `ecs` |
| `RESEND_API_KEY` | Resend API key. Empty: the app runs, emails stay `PENDING` | empty |
| `RESEND_FROM` | Sender address | `Kit Desk <onboarding@resend.dev>` |
| `RESEND_REDIRECT_TO` | Demo only: send every email to this address instead | empty |
| `RESEND_BASE_URL` | Resend's address (point it somewhere dead to demo a failure) | `https://api.resend.com` |

Real values go in `.env`, which is git-ignored. Never commit secrets.

## Emails (the outbox)

Booking and cancelling write an email row to the `notifications` table **in the same transaction** as the change. Nothing is sent during the request. A background worker (`OutboxWorker`, every 5 seconds) sends due emails through Resend:

- **No duplicates:** each email's id (`ntf_…`) is sent as Resend's `Idempotency-Key` on every attempt, so a retry after a lost reply can't send it twice. Workers lock the row they send and skip rows someone else holds.
- **Stability:** 5-second timeout per attempt; a failed attempt is retried after 1, 2, 4, 8 and 16 minutes (6 attempts). An email Resend can never accept (bad address) isn't retried.
- **Circuit breaker for setup problems:** if Resend refuses *us* rather than the email (bad or revoked API key, unverified sender, quota used up), the worker stops calling it for a minute at a time. Emails keep their attempts and stay `PENDING`, and once the setup is fixed the queue drains on its own.
- **When it fails for good:** the email is `FAILED`, the booking stays as it is, and staff see it in `GET /notifications` and can send it again with `POST /notifications/{id}/retry`.
- Every log line about sending an email carries the correlation id of the request that queued it.

To demo it: set `RESEND_API_KEY` in `.env`, and `RESEND_REDIRECT_TO` to the address of your Resend account (the test sender only delivers there). The `demo` profile retries after 5, 10, 20… seconds instead of minutes, and retries a refused key every 10 seconds. To show a failure, set `RESEND_BASE_URL=http://localhost:9` and restart: emails retry, then turn `FAILED` and appear in the staff list.

## Demo accounts

Loaded only with the **`demo` profile**, from `src/main/resources/db/demo/`. Docker Compose and the tests turn that profile on; a real deployment leaves it off, so these accounts never exist there. Every password is `password`.

> **Upgrading an existing local database:** the demo accounts moved out of migration `V2` (Nov 9). A database created before that fails Flyway's check on V2. Reset it once with `docker compose down -v`, then `docker compose up --build`.

| Email | Role | Notes |
|---|---|---|
| `staff@kitdesk.test` | Staff | Confirms pickups and returns |
| `alice@kitdesk.test`, `bob@kitdesk.test` | Student | Active subscription |
| `carol@kitdesk.test` | Student | Lapsed subscription (for the 403 demo) |
| `student01` … `student50@kitdesk.test` | Student | For the concurrency race script |

## Test front end

http://localhost:8080/app/ is a small test client (plain HTML and JavaScript in `src/main/resources/static/app/`). It only calls the API, so every rule is still the service's.

- Log in with the demo buttons. Students pick dates and see only the units free for all of them, book, and cancel. Staff see every booking, pick up, return, and the list of emails that failed for good, with **Retry**.
- Every answer shows its status, error code and correlation id.
- **Send last change again (same Idempotency-Key)** repeats the last booking, cancel, pickup or return with the same key: the service answers with the saved result instead of doing it twice.
- **Call the API with a forged token** swaps the token's role (student ↔ staff) but keeps its signature, and calls a staff-only operation: 401, because the signature no longer matches.

## Logs

Logs are JSON, one object per line (Elastic Common Schema). Each request writes one line when it ends (`http.method`, `url.path`, `http.status`, `durationMs`), and every line written while handling it carries its `correlationId`, the same id the client gets in the `X-Correlation-Id` header and in error bodies. The outbox worker logs under the id of the request that queued the email. To find one request: `docker compose logs app | grep <correlation id>`. Set `LOG_FORMAT=` (empty) for plain text.

## Trying it in Swagger UI

1. `POST /auth/login` with `{"email": "alice@kitdesk.test", "password": "password"}` and copy the `token`.
2. Click **Authorize** and paste the token.
3. Book with `POST /reservations`: send any UUID as `Idempotency-Key`, and a body like `{"unitId": "<an id from GET /models/{modelId}/units>", "startDate": "<today>", "endDate": "<today + 2>"}`.
4. Cancel, pickup and return also need `If-Match-Version`: the reservation's current `version`.
5. To see only the units free for some dates (contract 1.2.0): `GET /models/{modelId}/units?availableFrom=2026-12-07&availableTo=2026-12-09`. Without the two dates you get every unit, as in 1.1.0.
