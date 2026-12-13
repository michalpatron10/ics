# Insurance claim system

#### The aim of this system is to provide insurance companies and their associates with all the necessary tools to process insurance claims.

## Features

- Claim submission and tracking
- Document management
- Communication with claimants and collaborators
- Reporting and analytics
- Integration with other systems


##  Non-Functional Requirements

- customizability by configuration, 
- extendability
- securability
- scalability
- user-friendly

## Technical aspects

1. Programing language: Java 26
2. Backend frameworks: Spring, Spring Boot 4.2, Spring Modulith, Hibernate
3. Frontend framework: Angular, TypeScript
3. Build tool: Maven, npm
4. Database: PostgreSQL
5. Container service provider: Docker


## Architecture


See [architecture/README.md](architecture/README.md) for the proposed architecture and [architecture/decisions/](architecture/decisions/) for the decision records.

Key decisions: Spring Modulith modular monolith, database per tenant (PostgreSQL), Keycloak realm per tenant, embedded Operaton (Camunda 7 fork) with one process engine per tenant, tenant claim processes assembled from building blocks, Spring Cloud Gateway as BFF, Angular + PrimeNG UI, UUIDv7 IDs with per-tenant human claim numbers.

## Gateway tenant login

Access the backend through `http://localhost:8088/{tenant}/`, for example `http://localhost:8088/pzu/public/claims/30`. The gateway selects the OAuth2 registration named after the tenant and relays its access token to the backend after removing only the tenant path segment, so `/pzu/public/claims/30` reaches the backend as `/public/claims/30`. Gateway-owned first-segment paths (`actuator`, `oauth2`, `login`, `logout`, `error`, and `favicon.ico`) are reserved and cannot be used as tenant registration IDs. Configure each registration's issuer to the matching Keycloak realm, and configure the backend to trust that issuer and connect to the tenant's database.

The example registrations are `pzu` and `warta`. Configure each Keycloak client's authorization-code flow and allowed redirect URI, such as `http://localhost:8088/login/oauth2/code/warta`; the exported `warta` client currently allows only port 4200. See [ADR-0005](architecture/decisions/0005-gateway-as-bff.md#current-gateway-configuration) for details and current limitations.

### Backend Keycloak authorization

Each trusted issuer must have a unique realm name and a matching entry under `application.keycloak.tenants.<realm>` with its own `client-id` and `client-secret`. Provision a confidential Keycloak authorization-services client with service-account access and the tenant's resources and policies in each realm. The included `pzu` values preserve the existing local settings; provide real `WARTA_KEYCLOAK_CLIENT_ID` and `WARTA_KEYCLOAK_CLIENT_SECRET` values for `warta`. The checked-in realm exports do not contain these authorization clients. Requests for an unconfigured tenant fail closed rather than using another tenant's credentials.

Resource mappings are loaded on the first authorized request for each tenant and retained until the backend restarts; policy decisions are cached for five minutes with tenant-specific versions. Authentication and tenant setup are separate from policy enforcement. The `/api/config/` policy exemption still requires authentication. Request tenant context is thread-local and does not automatically propagate to asynchronous work.

## Repository structure

Target layout. Items marked *(planned)* don't exist yet.

```
ics/
├── pom.xml                         # Maven aggregator for backend + gateway (shared versions/BOMs)
├── architecture/                   # architecture overview + decisions/ (ADRs)
├── ics-backend/                    # Spring Modulith app
│   └── src/main/
│       ├── java/com/ics/backend/
│       │   ├── tenancy/            # (planned) split out of today's common/
│       │   ├── security/           # (planned) split out of today's common/
│       │   ├── process/            # (planned) Operaton engines per tenant, block registry, BPMN validation, task API
│       │   ├── claims/  documents/  communication/  integration/  reporting/  # communication, integration, reporting planned
│       └── resources/
│           ├── db/migration/       # domain Flyway scripts
│           ├── db/operaton/        # (planned) Operaton DDL vendored as Flyway scripts
│           └── processes/reference/  # (planned) reference BPMN + DMN copied to new tenants
├── ics-gateway/                    # (planned) Spring Cloud Gateway (BFF)
├── ics-webapp/                     # Angular + PrimeNG
│   └── src/app/
│       ├── core/                   # (planned) auth/session, tenant config, HTTP
│       ├── claims/  tasks/  documents/  admin/   # (planned)
│       └── forms/                  # (planned) user-task form components, registered by form ID
├── ics-containers/                 # local infra: postgres/, keycloak/ (one realm per tenant), gateway later
└── .github/workflows/              # (planned) CI filtered by path: backend, gateway, webapp
```

- **One monorepo.** A building block's Java code, element template, form component and API usually change together in one PR.
- **Backend modules are packages, not Maven modules.** Spring Modulith enforces their boundaries; split into artifacts only when a service is actually extracted.
- **Tenant processes are not stored here.** Each tenant's BPMN/DMN is tenant data, deployed through the admin endpoint into that tenant's database. The repo holds only the reference process and the block catalog.
- **Element templates should be generated from block code** and served by the admin API, so they can't drift from the Java implementation.
