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
| Web page | Static HTML, CSS and JavaScript modules, no build step and no library. See [The claim page](#the-claim-page) |

`GET /api/me` returns the user name, the user id (`sub`) and the granted scopes; it never returns a token. The page uses them to hide the decision buttons from people without the scope and from whoever submitted the claim. Policy still checks both on every call.

## The claim page

Three screens share one page: the review queue (`#duyet`), submit a claim (`#nop`), and follow or decide one (`#CLM-...`). A claim opens with one sentence saying where the money is, above a ribbon of 40 strands that stands for the invoice total. Strands leave the ribbon where money is cut (a wrong total, an excluded line, the customer's share, a used-up limit), the ribbon stops at a gate while a reviewer is needed, and it runs to the edge once the bank confirms the payout. Every amount is also plain text: the canvas is hidden from screen readers.

![The review queue in Vietnamese, headed "2 claims waiting for you". The first row, an invoice of 1,200,000 VND with a fraud score of 80, can only be rejected. The second, with a score of 45, needs the reviewer to enter an amount of at most 55,200,000 VND. Each row says how long the claim has waited.](../../docs/images/claim-review-queue.png)

*Two claims assessed by the real model on 31 December 2026: an invoice that had already been paid, and one with suspicious timing. The data is synthetic.*

Reviewers land on the queue: the claims they may decide, oldest first, each with the proposed amount, the reason it needs a person and how long it has waited. Claims they submitted themselves are listed apart, because someone else has to decide those. The list refreshes every 10 seconds, rests while the tab is hidden, and keeps the keyboard on the same claim when others come and go. After a decision the page offers the next claim but does not jump to it, so the reviewer still sees the payout arrive. If a colleague decides the open claim first, the page says so and offers the next one too. The decision buttons stay locked for the first second, because the second half of a double-click on a row would otherwise land on the button of a claim nobody has read yet. Policy returns at most 50 claims and the real total; the page says so when some are left out.

| File in `src/main/resources/static/` | Role |
| --- | --- |
| `claim-view.js` | Pure functions from the three API responses to everything the page says: headline, five steps, money table, fraud signals, which buttons are allowed. Amounts are `BigInt`, never floating point |
| `queue-view.js` | Pure functions for the queue: which screen an address opens, the text of each row, and which claim comes next. The reasons come from `claim-view.js`, so a row and its claim never disagree |
| `app.js` | DOM, polling and forms. It redraws only what changed, so polling never wipes an amount being typed, and it drops late answers for a claim that is no longer open |
| `api.js` | `fetch` with the CSRF header, RFC 9457 errors, and idempotency keys that are kept until a successful answer has been read in full |
| `ribbon.js` | The canvas. While the AI works it repaints a few dots, not the whole ribbon, because the model runs on the same CPU. It stands still for `prefers-reduced-motion` |

Invoice text and AI output are untrusted, so they reach the page only through `textContent`. Fonts are served from the Gateway because the Content Security Policy allows no other origin.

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

To work on the page alone, `make web-preview` (from the repo root, needs only Node) serves it on <http://127.0.0.1:8099> with recorded claims in every state, under the same Content Security Policy as the Gateway.

Keycloak must be running (`make infra-up` from the repo root) before the Gateway starts, because the login client reads the realm's discovery document at startup. The full demo setup is in the [claim demo runbook](../../docs/demo/README.md).

## Tests

- `KeycloakRealmTest` (unit) reads `infra/keycloak/insurbank-realm.json`: scopes are granted only through roles, the web client uses Authorization Code + PKCE with a single redirect URI, `policy-service` has only the behaviour scope, `sub` is mapped, and secrets are placeholders.
- `GatewayBffIT` runs the Gateway against a fake OpenID provider (JDK `HttpServer` that checks PKCE and client authentication) and Redis in Testcontainers: redirect to login, `401` for APIs without a session, PKCE login, session rotation and cookie flags, CSRF, token relay with stripped headers and prefix, logout at Keycloak, Bearer passthrough, expired and forged tokens, `413`, per-user `429`, page modules and fonts served byte for byte with the right content type, and no route to the AI service.
- `make web-test` (Node, runs in CI): the wording and money rules of `claim-view.js` and `queue-view.js` against recorded API responses, error handling and idempotency keys, and static rules such as no `innerHTML`, no inline script or style, no external URL.
- `make web-check` (Chromium through the AI service's Playwright, run locally): every recorded state at seven widths from 320 to 1920 px, contrast, keyboard use, typing during polling, lost connections, reduced motion, CPU use while waiting, and the review queue: deciding two claims in a row with the keyboard alone, an outage, a hidden tab, a late answer after the reviewer has moved on, a colleague deciding first, and a double-click that must not decide anything. Screenshots go to `target/web-shots/`.
