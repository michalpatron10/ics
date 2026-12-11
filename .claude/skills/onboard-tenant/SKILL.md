---
name: onboard-tenant
description: Onboard a new ICS tenant (insurance company) in the local environment - database, Flyway migration, Keycloak realm with a test user, backend datasource and trusted issuer - then verify it end to end. Use when the user asks to add, onboard or set up a tenant.
argument-hint: <tenant-id, e.g. ics_tenant3>
disable-model-invocation: true
---

# Onboard a tenant

Onboard tenant `$ARGUMENTS` in the local environment. Background: ADR-0001 (database per tenant), CLAUDE.md "Multi-tenancy". The tenant ID is used everywhere and must be identical in all places: database name, Keycloak realm name (and so the token issuer), `name` in the connection properties, and the trusted issuer URL.

This is the local, file-based setup. The target is a runtime onboarding API backed by an `ics_platform` catalog (architecture README §4.4); when that exists, this skill is obsolete.

## 0. Check before changing anything

1. Tenant ID: if `$ARGUMENTS` is empty, ask for it. It must match `^[a-z][a-z0-9_]*$` (it becomes a database and realm name). Propose `ics_tenantN` style if the user gives something else.
2. Infrastructure is up: `docker ps` shows `postgres_server` and `keycloak_server`. If not, start them with `docker compose up -d` in `ics-containers/` (Docker Desktop must be running).
3. The tenant does not exist yet. Check each and stop with a report if any exists, unless the user wants to complete a partly onboarded tenant (then skip the steps that are done):
   - database: `docker exec postgres_server psql -U postgres -tAc "select 1 from pg_database where datname='<id>'"`
   - realm: `curl -s -o /dev/null -w '%{http_code}' http://localhost:8180/realms/<id>` (404 = free)
   - file `ics-backend/src/main/resources/db/connections/<id>.properties`
   - issuer `http://localhost:8180/realms/<id>` in `ics-backend/src/main/resources/application.yaml`
4. Tell the user what you are about to create (the list below) before doing it.

## 1. Database

```bash
docker exec postgres_server psql -U postgres -c "CREATE DATABASE <id>;"
```

Also append `CREATE DATABASE <id>;` to `ics-containers/init-databases.sql`, so a fresh Postgres container creates it too.

## 2. Schema (Flyway)

The backend migrates only the default tenant at startup (open item: per-tenant Flyway), so run the same migrations with the Flyway CLI image. Keep its version equal to the app's `flyway-core` (check `~/.m2/repository/org/flywaydb/flyway-core/` or the dependency tree). Running real Flyway writes `flyway_schema_history`, so the database stays compatible once the app migrates every tenant itself. Never apply the SQL files directly with psql.

Run from the repo root in Git Bash (`MSYS_NO_PATHCONV=1` stops Git Bash from rewriting the container paths):

```bash
MSYS_NO_PATHCONV=1 docker run --rm --network local \
  -v "$(pwd -W)/ics-backend/src/main/resources/db/migration:/flyway/sql" \
  flyway/flyway:12.11.0 \
  -url=jdbc:postgresql://postgres_server:5432/<id> -user=postgres -password=postgres migrate
```

Check: `docker exec postgres_server psql -U postgres -d <id> -c "\dt"` lists `claim` and `flyway_schema_history`.

## 3. Keycloak realm

Same shape as the existing tenant realms: public client `ics-webapp-client` with password grant (local testing) and the webapp redirect, plus one test user. Ask the user for the test user's name and password; default to `user` / `user` if they don't care. Use Git Bash with `MSYS_NO_PATHCONV=1`:

```bash
export MSYS_NO_PATHCONV=1
K="docker exec keycloak_server /opt/keycloak/bin/kcadm.sh"
$K config credentials --server http://localhost:8080 --realm master --user admin --password admin --config /tmp/kcadm.config
$K create realms --config /tmp/kcadm.config -s realm=<id> -s enabled=true
$K create clients --config /tmp/kcadm.config -r <id> -s clientId=ics-webapp-client -s publicClient=true \
  -s directAccessGrantsEnabled=true -s standardFlowEnabled=true \
  -s 'redirectUris=["http://localhost:4200/*"]' -s 'webOrigins=["http://localhost:4200"]'
$K create users --config /tmp/kcadm.config -r <id> -s username=<user> -s enabled=true -s emailVerified=true \
  -s email=<user>@<id>.test -s firstName=Test -s lastName=<id>
$K set-password --config /tmp/kcadm.config -r <id> --username <user> --new-password <password>
```

Inside the container Keycloak listens on 8080; from the host it is 8180. Check: `http://localhost:8180/realms/<id>/.well-known/openid-configuration` returns 200.

The realm lives only in the local Keycloak database. Tell the user it is not in the repo, so other developers must run this skill too, and that it is lost if the Postgres container is recreated while its volume is misconfigured (see `ics-containers/docker-compose.yml`).

## 4. Backend configuration

1. Create `ics-backend/src/main/resources/db/connections/<id>.properties`, same format as `ics_tenant1.properties`:
   ```properties
   name=<id>
   datasource.url=jdbc:postgresql://localhost:5432/<id>
   datasource.username=postgres
   datasource.password=postgres
   datasource.driver-class-name=org.postgresql.Driver
   ```
2. Add `- http://localhost:8180/realms/<id>` to `ics.security.trusted-issuers` in `application.yaml`.

Both are read at startup: the backend must be restarted. Ask the user to restart it (they usually run it from IntelliJ); do not start or kill it yourself unless asked.

## 5. Verify end to end

After the restart:

```bash
TOKEN=$(curl -s -X POST http://localhost:8180/realms/<id>/protocol/openid-connect/token \
  -d grant_type=password -d client_id=ics-webapp-client -d username=<user> -d password=<password> \
  | sed -E 's/.*"access_token":"([^"]+)".*/\1/')
curl -s -w ' (%{http_code})\n' -X POST http://localhost:8080/claims -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"claimNumber":"ONBOARD-CHECK-1","claimStatus":"OPEN","claimType":"OTHER","claimDescription":"Onboarding check","claimDate":"2026-01-01T00:00:00"}'
curl -s -w ' (%{http_code})\n' http://localhost:8080/claims/<returned id> -H "Authorization: Bearer $TOKEN"
```

Expected: 200 with an ID, then 200 with the claim. Then confirm the claim landed in the new tenant's database and not in the default one:
`docker exec postgres_server psql -U postgres -d <id> -c "select id, claim_number from claim"`.

Ask whether to keep or delete the check claim.

## 6. Report

Summarize: what was created (database, migration version, realm, client, test user with credentials, the two repo files), the verification results, and what is local-only (database and realm). The repo changes (`init-databases.sql`, the properties file, `application.yaml`) are uncommitted; ask before committing, on a branch if the user is not on `main` by choice.

## Troubleshooting

- 401 with a valid token: the issuer is missing from `trusted-issuers`, or the backend was not restarted.
- 500 `relation "claim" does not exist`: step 2 did not run against this database.
- 500 about an unknown lookup key / `Cannot determine target DataSource`: the properties file is missing or its `name` differs from the realm name; restart after fixing.
- Flyway "Connection refused": the container is not on the `local` network or `postgres_server` is not running.
