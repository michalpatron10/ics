# ADR-0005: Spring Cloud Gateway as entry point and BFF

Status: proposed

## Context

The SPA currently runs the OIDC code flow itself (`angular-oauth2-oidc`) and holds tokens in the browser. The tenant (realm) has to be selected before login. We also want one public origin for the SPA and the API, and room to split the backend later.

## Decision

Spring Cloud Gateway is the only public entry point:

- **Routing:** it serves the Angular app and proxies `/api/**` to the backend.
- **Tenant selection:** a path prefix maps to a Keycloak realm. The gateway currently uses explicitly configured OAuth2 registrations named after tenants; dynamic resolution from the proposed tenant catalog remains future work.
- **BFF:** the gateway runs the code flow, keeps tokens in its session, and adds `Authorization: Bearer` to backend calls (`TokenRelay`). The browser gets only an HTTP-only, SameSite session cookie, and CSRF protection is applied at the gateway.
- **Backend:** stays a stateless resource server that validates tokens against trusted issuers. It does not trust the gateway blindly.

## Consequences

- No tokens in browser storage, following the OAuth 2.0 for Browser-Based Apps guidance. The SPA's auth code shrinks to "call `/api`, redirect to `/login` on 401".
- The gateway holds sessions. With more than one instance it needs a shared session store (Spring Session + Redis/JDBC).
- One more component to run locally. Add it to `ics-containers` or run it as a separate Spring Boot module.
- If the BFF is postponed, the gateway can still route while the SPA keeps `angular-oauth2-oidc`. In that case the SPA has to choose the realm/issuer per tenant, but `environment.ts` currently hardcodes `ics-realm`, which is not one of the backend's trusted issuers.

## Current gateway configuration

- `/{tenant}/**` selects the OAuth2 registration named `{tenant}` and forwards to the backend after removing only the tenant path segment. For example, `/pzu/public/claims/30` reaches the backend as `/public/claims/30`; this replaces the previous `/pzu/resource/claims/30` convention, which reached the backend as `/claims/30`. The first path segments `actuator`, `oauth2`, `login`, `logout`, `error`, and `favicon.ico` are reserved for gateway endpoints and cannot be tenant registration IDs. An unknown registration returns 404; switching tenants starts a new login before any token is forwarded.
- Register each tenant explicitly under `spring.security.oauth2.client.registration`, using the realm name as its registration ID, and configure its provider's `issuer-uri` to that same realm. The backend must separately trust that issuer and have a matching tenant database.
- Each Keycloak client must enable the authorization-code flow and allow the gateway's exact callback, for example `http://localhost:8088/login/oauth2/code/warta`. The checked-in `warta` example uses the existing public client with PKCE; the exported client currently allows only port 4200 and must be updated in Keycloak. Configure a confidential client and its secret instead when required by the deployment.
- One browser session holds one active login; visiting another tenant replaces the active login after authentication. The current gateway disables CSRF protection; enable it before exposing state-changing operations to untrusted browser origins.
