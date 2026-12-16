# CLAUDE.md

Double-entry ledger API (Java 25, Spring Boot 4) on Cloud Run + Cloud SQL PostgreSQL 16, provisioned with Pulumi TypeScript.

## Layout

- `app/`: Spring Boot service. `domain/LedgerService.java` holds all money logic; `api/` holds HTTP only.
- `app/src/main/resources/db/migration/`: Flyway migrations, the only source of schema.
- `infra/`: Pulumi program (`index.ts`) and mock-based tests (`tests/infra.test.ts`).
- `scripts/`: GCP bootstrap, Bitbucket OIDC credentials, smoke test.
- `.github/workflows/` and `bitbucket-pipelines.yml`: CI/CD.

## Commands

- API tests (needs Docker for Testcontainers): `cd app && ./mvnw verify`
- Run locally: `docker compose up -d --build --wait`, then `bash scripts/smoke-test.sh http://127.0.0.1:8088`, then `docker compose down -v`
- Infra checks: `cd infra && npm ci && npm run typecheck && npm test`
- Preview infra: `cd infra && pulumi preview`

## Ledger invariants (never break these)

- Never bypass idempotency checks: every transfer goes through `LedgerService.transfer` with an `Idempotency-Key`, and a reused key with a different request must return 409.
- Every transfer writes exactly one DEBIT and one CREDIT entry with the same amount and currency, in one transaction.
- Balances are derived from entries; never add a stored balance column.
- Amounts are `long` minor units; never use `double`, `float` or `BigDecimal` with fractions for money.
- Lock accounts with `SELECT ... ORDER BY id FOR UPDATE` before checking funds; keep the id ordering to avoid deadlocks.
- Transfers and entries are append-only; correct mistakes with a reversing transfer, never `UPDATE` or `DELETE`.
- Only accounts with `allow_negative` may go below zero.

## Database rules

- Always verify Flyway migrations before modifying entities or queries: read the current schema in `db/migration` first.
- Never edit a migration that has been applied; add a new `V<n>__description.sql` instead.
- Keep the append-only and balance triggers in place; tests depend on them.

## Security rules

- No secrets in code, config files or images; the DB password comes from Secret Manager via `SPRING_DATASOURCE_PASSWORD`.
- No service account keys; CI authenticates with OIDC (Workload Identity Federation) only.
- The runtime service account keeps only `roles/cloudsql.client` and `secretAccessor` on its own secret.
- Keep Cloud Run private (`allowUnauthenticated: false`) and Cloud SQL without authorized networks.

## Before finishing a change

Run `./mvnw verify` in `app/` and the infra checks; update the smoke test and README if the API changes.
