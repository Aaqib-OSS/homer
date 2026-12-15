---
status: accepted
date: 2026-05-18
deciders: Lukáš Vlk
amended: 2026-08-11, 2026-10-09, 2026-10-25, 2026-11-20, 2026-12-15
superseded-by: ADR-0120
---
# ADR-0011: Cookie-based console authentication (username + password)

## Context and Problem Statement

Until now the Homer console authenticated by asking the user to paste
a long-lived bearer token into a single-input login page. The token
was held in `localStorage` and replayed by every fetch / SSE request.
Audit P0 #6's short-term phase added forced clearing on a 401, but
deferred the real fix — replace the localStorage token with a real
login flow backed by an `HttpOnly` session cookie — under "needs ADR".
P1 #19 (open redirect race: login sets the token then routes to
`/processes` before the new auth state is reflected in React Query
caches) is a symptom of the same design and is closed by the same
change.

Operators also wanted **multiple console users** with the same
per-user endpoint allowlist that Bearer tokens already carry, so that
read-only operators and admins can share a single deployment.

CLI / MCP / webhook callers must keep working unchanged. The new
scheme must plug into the existing `AuthConfig.Combined` machinery
([ADR-0010](0010-auth-schemes.md)) so a single deployment can serve
cookie-auth to browsers and bearer/HMAC to scripts and webhooks at
the same time.

## Decision Drivers

- Browser JS must not be able to read the credential — rules out
  any localStorage-based design (XSS replays the token verbatim).
- Closing P0 #6 and P1 #19 in one change, without touching the
  existing `bearer` / `hmac` flows.
- Multi-user with the existing `EndpointMatcher` allowlist — no new
  per-user permission model.
- Single-node deployment invariant ([memory](../../README.md)) — no
  distributed session stores, no Redis.
- Schema / model / doc drift is a known pain point (root §10) — keep
  `AuthConfig.Password` shaped like the existing variants so the
  exhaustive `when` blocks catch drift at build time.
- Operator UX: hashes go into `homer-config.yaml`; we must not invite
  pasted plaintext passwords. A first-class CLI subcommand
  (`agentdebug hash-password`) is the affordance.

## Considered Options

- **A.** Signed (HMAC-only, not encrypted) `HttpOnly` cookie with a
  JSON payload of `{username, exp, ver}`. Bcrypt-hashed passwords in
  the config. Multi-key MAC for zero-downtime rotation. Rate-limited
  login route at 5/min per remote IP. Constant-time-ish unknown-user
  path via a baked-in dummy bcrypt hash. Mounted alongside
  `bearer`/`hmac` via the existing `Combined` wrapper.
- **B.** Encrypted (AES-GCM) cookie containing the full session state.
- **C.** Server-side session store (in-memory map of session-id → user)
  with a random opaque cookie.
- **D.** OIDC / external identity provider.

## Decision Outcome

Chosen option: **A**, because:

- HMAC-signed cookies are the minimum needed property: integrity +
  authenticity. The only data in the payload is `{username, exp}`,
  which is **not** a secret — the holder already knows their own
  username and TTL. Encryption (Option B) adds a key-management
  burden with no actual data to protect.
- A server-side store (Option C) would break the single-node
  invariant the moment we ship a second replica, and gains nothing
  for the cookie payload we actually have. Same problem as B in
  reverse: solving a problem we don't have.
- OIDC (Option D) is the right answer for a multi-tenant SaaS, but
  Homer is operator-deployed for one team at a time. Pinning a
  password-only flow now does not preclude an OIDC-backed flow
  later as a new `AuthConfig` variant.
- `Combined` already exists from [ADR-0010](0010-auth-schemes.md);
  `Password` joins as a third variant with the same `EndpointMatcher`
  allowlist, so cookie-auth and bearer/HMAC coexist on the same
  deployment without code-path special-casing.

> **Amendment (2026-10-09) —** Per-user `endpoints` and `EndpointMatcher` were removed for every principal by [ADR-0037](0037-grants-authorization.md); grants replace them.

### Critical invariants the implementation must preserve

These came out of design review and are tested explicitly. Future
edits to `Application.kt` / `SessionAuth.kt` must keep them:

1. **`Sessions` plugin installed before `Authentication`.** Ktor
   enforces this at plugin-install time; the wiring depends on it.
2. **`SameSite=Lax`, not `Strict`.** With CORS pinned to explicit
   origins and JSON-only on mutating endpoints, Lax is materially as
   safe as Strict and avoids the deep-link bounce. The JSON-only
   requirement is the real boundary.
3. **HMAC, not encryption.** The cookie's JSON payload is plaintext.
   Anyone who can read the cookie can read `username` / `exp` / `ver`.
   `ver: Int = 1` future-proofs format migrations — bump it and
   reject old payloads on sight.
4. **Two-secret rotation, multi-key on read.** `sessionSecret`
   (required) + `sessionSecretPrevious` (optional). Ktor's built-in
   `transform(...)` list **chains** transformers (sign with A then
   with B), not multi-key fallback. The code uses a custom
   `MultiKeyMacTransformer` that tries each key in order on read and
   only signs with `current` on write. Rotation flow is:
   set previous = old / current = new, deploy, wait `sessionTtlMin`,
   drop previous.
5. **Constant-time-ish user-not-found.** Always run bcrypt verify,
   even when the username doesn't exist — against a dummy hash
   produced via `PasswordVerifier.dummyHashAtCost(scheme.bcryptCost)`
   — so a 401 takes the same wall-clock time as wrong-password.
   The dummy must be bound to the configured cost: a fixed cost-12
   constant would reintroduce the oracle whenever the operator
   deviates from 12 (cost-4 real verify ≈ 5 ms, cost-12 dummy ≈
   250 ms = 50× asymmetry). The dummy is memoized per cost in
   `PasswordVerifier` and pre-warmed at server startup so the very
   first unknown-user login is no slower than subsequent ones.
6. **Per-IP rate limit on `/auth/login`.** 5/min, keyed by
   `call.request.local.remoteHost`. The existing `global` limiter is
   too coarse to defend against a 1-RPS guesser.
7. **Auth routes outside `authenticate(...)`.** `/login` is by
   definition unauthenticated. `/logout` must be idempotent (a stale
   cookie + valid bearer should still clear the cookie, not 401).
   `/me` reads the session directly so it isn't mis-authenticated as
   the bearer principal by `FirstSuccessful`.

   > **Amendment (2026-11-20) — `/me` answers a bearer header first when a `bearer` scheme
   > is configured and the session otherwise, still outside `FirstSuccessful`; see the
   > amendment below.**
8. **`provider("auth-session")`, not `session<T>()`.** Ktor 3.4's
   built-in `session<T>()` provider does not give access to
   `call.request.path()` for the per-user endpoint check. The
   custom provider mirrors the Bearer block's shape.

> **Amendment (2026-10-09) —** The per-user endpoint check is gone, see ADR-0037.

> **Amendment (2026-10-09) —** `SameSite` is configurable since [ADR-0028](0028-cross-origin-cookie-auth-samesite.md) (`cookieSameSite`, default `Lax`).

### Consequences

- Good: P0 #6 (long-term) and P1 #19 close in one change. Browser JS
  no longer holds the credential.
- Good: Multi-user with per-user endpoint allowlists reuses
  `EndpointMatcher` — no new permission model.
- Good: Coexistence with `bearer` / `hmac` via `Combined` — CLI and
  webhook clients keep working unchanged on the same deployment.
- Good: Operators paste bcrypt hashes, not plaintext, courtesy of
  `agentdebug hash-password`.
- Bad: `AuthConfig` sealed-class grows again. Mitigated by
  compiler-enforced exhaustiveness — the build fails if a `when`
  branch is forgotten.
- Bad: `Combined` invariant set grows (`at most one Password`)
  alongside the existing `at most one Bearer / one HMAC`. Enforced
  at `init` time; `AppConfigSerializerTest` covers the path.
- Bad: HTTP-only deployments behind a TLS-terminating reverse proxy
  must opt out of `cookieSecure` explicitly. Default is `true`. The
  README and SERVER.md call this out.
- Bad: The `MultiKeyMacTransformer` is a one-off — it exists because
  Ktor's built-in transformers chain rather than fall back. If Ktor
  ever ships native multi-key MAC, this class becomes deletable.

> **Amendment (2026-08-11) —** Superseded by ADR-0037: grants replace endpoint allowlists.

## Pros and Cons of the Options

### Option A — Signed `HttpOnly` cookie (chosen)

- Good: Smallest change that gets browser JS out of the credential
  path. Minimum cryptography — HMAC-SHA256.
- Good: Reuses existing `EndpointMatcher`, `Combined`, `SysEnvResolver`
  (`@SYSENV:` plumbing for the secret), and `register(RateLimitName(...))`
  paths.
- Neutral: Requires operators to mint hashes — `agentdebug
  hash-password` makes this a single command.
- Bad: Cookie payload is plaintext (signed only). Acceptable because
  the payload contains no secret data.

### Option B — Encrypted cookie

- Good: Payload is opaque to the holder.
- Bad: Adds a key-management surface for no actual data to protect.
- Bad: AES-GCM in a Java/Kotlin stack pulls in nonce-management
  complexity for a problem we don't have.

### Option C — Server-side session store

- Good: Revocation is trivial (`store.remove(id)`).
- Bad: First step away from the single-node invariant. Solving for
  revocation we can already approximate by dropping the user from
  `homer-config.yaml` (next request 401s via the existing user-lookup
  check in `passwordSessionProvider`).
- Bad: New persistence boundary, new failure mode, new test surface.

### Option D — OIDC / external IdP

- Good: Eventually right for multi-tenant SaaS Homer.
- Bad: Multi-week protocol work for a deployment shape Homer doesn't
  serve today. Can be added later as a new `AuthConfig` variant
  without invalidating this decision.

## More Information

- Closes audit P0 #6 (long-term phase) and P1 #19.
- Companion ADR: [ADR-0010](0010-auth-schemes.md) — Bearer / HMAC /
  Combined / Unsecured. `Password` joins that family.
- Reference: `SERVER.md` § Password Authentication.
- Reference: `app/README.md` § Authentication (Endpoints table).

## Amendment (2026-10-25): the Compose quick start signs in with the admin token

The Docker Compose quick start (`.env.example`) now sets `AUTH_ENABLED=true` and
`CONSOLE_ALLOW_BEARER=true`, so the console offers the legacy Token tab and the
browser keeps `HOMER_ADMIN_TOKEN` in `localStorage`, the exposure this ADR
removed. Before, the console ran unauthenticated against the bearer-only example
backend and every API call got a 401. The release image ships no tool that
produces the bcrypt hash a `password` scheme needs (agentdebug's
`hash-password` exists only in `HOMER_DEBUG=1` builds), so cookie sign-in cannot
be set up from the quick start alone.

Rejected: shipping a hash tool in the release image, or defaulting to a
`password` or combined scheme with a generated hash (more surface and a second
secret to manage in a first run); and the unsecured `config-local.json`, which
stays opt-in. This is acceptable because the stack binds to `127.0.0.1` and the
setting is documented as a quick-start one. Cookie sign-in with
`CONSOLE_ALLOW_BEARER` off remains the recommendation for any real deployment.

## Amendment (2026-11-20): `/me` also answers a bearer token

`GET /api/v1/auth/me` is mounted whenever a `bearer` or `password` scheme is
configured, and reads its credential itself, still outside `authenticate(...)`.
When a `bearer` scheme is configured, a request carrying `Authorization: Bearer`
is answered for that token: its name, role and grants. A stale or unknown token
gets `401` with no fallback to the session cookie. Every other request is
answered for its cookie, exactly as invariant 7 describes. The secured routes keep
`FirstSuccessful` in `apiAuth` order, so a request carrying both credentials can
be described by `/me` as the bearer principal while a secured route acts as the
cookie user. For example, a same-origin bearer console holding a valid token next to
a leftover cookie of another user. (A stale token is a different case: `/me` answers
`401`, and the console falls back to `/heartbeat`, which the cookie passes, so it
shows no capabilities.) That gap is UI-only: both credentials sit in the same
browser, and every route still authorizes the principal it authenticated. Why the
console needs this: [ADR-0059](0059-console-plugins-are-runtime-loaded-modules.md)
(amendment of 2026-11-20).

## Amendment (2026-11-20): the login form gates its endpoint and bearer mode

An `endpoint=` on the login URL that is not one of the operator's saved instances is attacker-suppliable:
a link to the console's trusted origin could aim the credential POST at any host. The form therefore
requires an explicit trust confirmation for such an endpoint until the field is edited to a saved
instance (on a login page opened without `endpoint=`, a typed endpoint is the operator's own
decision and is not gated); the sign-in
button is disabled meanwhile and the submit handler re-checks it. When the operator pins an allowlist,
an off-allowlist endpoint is refused with a message before the request, because the CSP `connect-src`
would otherwise block it opaquely. The form offers bearer mode only when `CONSOLE_ALLOW_BEARER` is set,
because a bearer token lives in `localStorage`. Otherwise it opens in cookie mode whatever `mode=` or the
saved instance's mode says, and shows no toggle. With it set, the initial mode is the URL's, else the
saved instance's, else bearer, because that setting marks a bearer-only backend that cannot accept a
password. This is the form only: the API client still follows the active instance's saved mode, and the
seeded default instance is bearer when `auth.mode` is bearer.

## Amendment (2026-12-15): the OIDC session cookie is encrypted

[ADR-0120](0120-oidc-browser-login.md) adds an OIDC browser login whose session cookie
carries a refresh token. A credential in the cookie is a secret the holder must not read,
so the OIDC cookie is encrypted (AES-256-GCM) instead of only signed: invariant 3's
"HMAC, not encryption" is amended for that cookie alone, and the password cookie keeps
its signed plaintext payload. The OIDC keys are derived by HKDF from `sessionSecret`,
with `sessionSecretPrevious` for rotation, rather than reusing the MAC-only
`MultiKeyMacTransformer` of invariant 4.
