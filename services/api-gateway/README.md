# API Gateway

Spring Cloud Gateway (WebFlux) on port 8080, with health and metrics on a separate management port, 8084. It is the only entry point for the browser and works as a **backend-for-frontend (BFF)**: users log in with Keycloak, the access token stays in the Gateway's server-side session, and JavaScript never sees a token ([week 10 design](../../docs/plans/2026-12-21-claim-submission-week10-design.md)). API clients that already hold a token can call the same routes with `Authorization: Bearer`.

## Features

| Concern | How |
| --- | --- |
| Browser login | `oauth2Login` against the Keycloak realm `insurbank`, Authorization Code + PKCE (S256), confidential client `insurbank-web`. The session id rotates at login; the `SESSION` cookie is `HttpOnly` and `SameSite=Lax` |
| Token to services | `TokenRelay` adds the user's access token (refreshed when needed) to every routed call. Tokens are stored in the web session, so they disappear at logout or when the session expires |
| API clients | A second security chain accepts `Authorization: Bearer` on `/api/**` as an OAuth2 resource server (same issuer): stateless, no session, no CSRF. Expired or forged tokens get `401` |
| CSRF | Cookie `XSRF-TOKEN` (readable by JavaScript) must be echoed in `X-XSRF-TOKEN` on every browser `POST`, otherwise `403` |
| Logout | `POST /logout` ends the Gateway session and then the Keycloak session (RP-initiated logout), so switching between `officer` and `reviewer` asks for a password again |
| Rate limiting | Redis token bucket per user (`sub`) and route: claim submissions and reviews default to 1 request/s with a burst of 5 (`CLAIM_COMMANDS_REPLENISH_RATE`, `CLAIM_COMMANDS_BURST_CAPACITY`); payment calls 20/s, burst 40. Excess requests get `429` |
| Upload size | `POST` claim bodies above 6 MB get `413` before reaching Policy |
| Headers | `Cookie` and `X-XSRF-TOKEN` are removed before forwarding; responses carry a strict Content Security Policy (`script-src 'self'`, no inline script or style, `frame-ancestors 'none'`) |
| Metrics | `/actuator/health`, `/actuator/info` and `/actuator/prometheus` are served on port 8084 only. They need no token, so they stay off the public port; API routes do not answer on 8084 |
| Web page | Static HTML + vanilla JavaScript in `src/main/resources/static/`: submit an invoice image, follow OCR, invoice check, assessment, Fraud Score, behaviour signals and payout, and approve or reject as a reviewer |

`GET /api/me` returns the user name and granted scopes for the page (to show the reviewer buttons); it never returns a token. Policy still checks the scopes on every call.

## Routes

| Path | Target | Notes |
| --- | --- | --- |
| `POST /api/policy/v1/claims`, `POST /api/policy/v1/claims/{claimId}/review` | Policy Service (8081) | Rate-limited, 6 MB body limit |
| `/api/policy/**` | Policy Service (8081) | |
| `/api/payment/**` | Payment Service (8082) | Rate-limited |

The `/api` prefix and the service name are stripped (`/api/policy/v1/claims` → `/v1/claims`). The AI service is not exposed: only Policy calls it, with its own service-account token.

## Configuration

| Variable | Default | Meaning |
| --- | --- | --- |
| `JWT_ISSUER_URI` | `http://localhost:9000/realms/insurbank` | Keycloak realm, used for login and for Bearer validation |
| `GATEWAY_CLIENT_ID` / `GATEWAY_CLIENT_SECRET` | `insurbank-web` / none | Confidential client of the realm; the secret must match `.env` used by Keycloak |
| `POLICY_SERVICE_URL`, `PAYMENT_SERVICE_URL` | `http://localhost:8081`, `http://localhost:8082` | Route targets |
| `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD` | `localhost`, `6379`, none | Rate limiter |
| `SESSION_COOKIE_SECURE` | `false` | Set to `true` behind HTTPS |

Sessions live in memory, so run **one instance**; several instances would need a shared session store (Spring Session with Redis).

## Build and run

```bash
mvn -B verify                       # unit tests + GatewayBffIT (needs Docker for Redis)
java -jar target/api-gateway-0.1.0-SNAPSHOT.jar
```

Keycloak must be running (`make infra-up` from the repo root) before the Gateway starts, because the login client reads the realm's discovery document at startup. The full demo setup is in the [claim demo runbook](../../docs/demo/README.md).

## Tests

- `KeycloakRealmTest` (unit) reads `infra/keycloak/insurbank-realm.json`: scopes are granted only through roles, the web client uses Authorization Code + PKCE with a single redirect URI, `policy-service` has only the behaviour scope, `sub` is mapped, and secrets are placeholders.
- `GatewayBffIT` runs the Gateway against a fake OpenID provider (JDK `HttpServer` that checks PKCE and client authentication) and Redis in Testcontainers: redirect to login, `401` for APIs without a session, PKCE login, session rotation and cookie flags, CSRF, token relay with stripped headers and prefix, logout at Keycloak, Bearer passthrough, expired and forged tokens, `413`, per-user `429`, and no route to the AI service.
