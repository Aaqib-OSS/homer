---
status: accepted
date: 2026-12-15
amended: 2026-12-17, 2026-12-18
deciders: Homer maintainers
---
# ADR-0120: OIDC browser login — Homer as confidential client, Nimbus, encrypted refresh cookie

## Context and Problem Statement

Homer's HTTP API has bearer tokens, HMAC body signatures and password
sessions ([ADR-0010](0010-auth-schemes.md),
[ADR-0011](0011-cookie-based-console-auth.md)). Teams want to sign in
to the console with their organisation's identity provider (IdP): the
IdP decides who a user is, and Homer's config decides what they may do.
Homer is deployed by many organisations, so the feature must stay
IdP-agnostic: no provider is named in code, defaults or UI. Option D of
ADR-0011 anticipated exactly this: an OIDC-backed flow added later as a
new `AuthConfig` variant, not a rewrite of the password flow.

## Decision Drivers

- [ADR-0011](0011-cookie-based-console-auth.md): no credential may be
  readable by browser JavaScript.
- [ADR-0016](0016-cookie-auth-csrf-protection.md): cookie-authenticated
  requests need the CSRF guard.
- [ADR-0037](0037-grants-authorization.md): authority is grants-based
  and resolved through the current config.
- [ADR-0047](0047-security-by-design-and-threat-model.md) §12 rules 1,
  4, 5 and 7: name the trust boundary, bound every caller-multiplied
  resource, shed rather than queue, and keep secrets out of argv, logs,
  spans and error text.
- The Ktor version is pinned by workarounds
  [W-001](../workarounds.md) and [W-002](../workarounds.md); a Ktor
  bump reopens both.
- Revocation must take effect without a server-side session store and
  without full-page re-logins.

## Considered Options

- **Where the browser flow runs:** Homer as a confidential client
  (backend-for-frontend) vs the console as a public client holding
  tokens and sending `Bearer <jwt>`.
- **How a user gets authority:** claim → `role`/`grants` mapping in
  config with a required access gate vs listing users in config.
- **Session keep-alive:** short session with full-page re-login vs a
  server-side refresh-token store vs an encrypted cookie carrying the
  refresh token, renewed in the background.
- **Library:** Ktor 3.6 `ktor-server-auth-oidc` (experimental) vs
  Nimbus `oauth2-oidc-sdk` vs Ktor `OAuth` + `java-jwt`/`jwks-rsa` vs
  pac4j.
- **Claims source:** ID token vs access token.
- **Authority outside a request** (run owners: sub-runs,
  continuations, hooks, dispatch, MCP): a snapshot on the run vs none
  outside a request vs last-confirmed authority per principal,
  persisted.
- **Without a refresh token:** allow refresh-less sessions vs refuse
  the login.

## Decision Outcome

Chosen options, decision by decision:

| Decision | Options | Chosen, and why |
|---|---|---|
| Where the browser flow runs | Homer as confidential client (backend-for-frontend) vs console as public client holding tokens and sending `Bearer <jwt>` | **Homer as confidential client.** The browser only ever holds Homer's `HttpOnly` cookie: ADR-0011 forbids credentials readable by browser JavaScript, and an XSS on a tool that runs agents with credentials would replay the token. The console change shrinks to a button. |
| How a user gets authority | Claim → `role`/`grants` mapping in config with a required access gate vs users listed in config | **Mapping.** Membership is managed at the IdP; a user passing no rule is refused, never admitted with zero rights. |
| Session keep-alive | Short session + full-page re-login vs server-side refresh-token store vs **encrypted cookie carrying the refresh token, renewed in the background** | **Encrypted cookie.** No page reloads, revocation within `refreshIntervalSec` (default 600 s), no server-side session state, survives restarts. |
| Library | Ktor 3.6 `ktor-server-auth-oidc` (experimental) vs **Nimbus `oauth2-oidc-sdk`** vs Ktor `OAuth` + `java-jwt`/`jwks-rsa` vs pac4j | **Nimbus.** Stable; supports revocation and background discovery; `redirect_uri` comes from config. A spike showed the Ktor plugin works only with its sessions disabled, cannot boot while the IdP is down, builds `redirect_uri` from `X-Forwarded-*`, has no revocation, and would force a Ktor bump (reopening W-001/W-002). Hand-composing Ktor `OAuth` + a JWT library would hand-write `nonce`/`azp`/discovery/refresh. pac4j wraps Nimbus with a conflicting session model. Revisit the Ktor plugin once it is stable. |
| Claims source | ID token vs access token | **ID token by default** (`claimsFrom: idToken`), `accessToken` optional: not every IdP issues JWT access tokens; the ID token's `aud` is always the client id. |
| Authority outside a request (run owners: sub-runs, continuations, hooks, dispatch, MCP) | Snapshot on the run vs none outside a request vs **last-confirmed authority per principal, persisted** | **Last-confirmed authority**: written at every login and renewal, deleted when a renewal is refused, ignored after `sessionMaxAgeMin`, mapped through the *current* config. |
| Without a refresh token | Allow refresh-less sessions vs **refuse the login** | **Refuse.** A refresh-less session either reloads every interval or loses revocation; the fix is `scopes` (`offline_access`) or `authParams`. |

### Mechanism summary

The later issues of #630 implement this; it is recorded here so they
share one decision:

- `AuthConfig.Oidc` (`!<oidc>`) sits inside `combined`, at most one.
- `AuthConfig.Oidc` mirrors the internal `OidcSettings` field-for-field instead of
  serving as the runtime settings itself: the config type is the serializable,
  schema- and doc-bound surface operators write, while the flow consumes an internal
  type that may change without moving the config contract.
- Principals are `oidc:<principalClaim>`, with the default claim `sub`.
- Routes: `GET /api/v1/auth/methods`,
  `GET /api/v1/auth/oidc/login`, `GET /api/v1/auth/oidc/callback`.
- Authorization Code + PKCE S256, with `state` and `nonce` in a
  10-minute encrypted state cookie.
- The session cookie is AES-256-GCM, with keys derived by HKDF from
  `sessionSecret`; rotation uses `sessionSecretPrevious`.
- Renewal happens every `refreshIntervalSec` (default 600 s). An
  unreachable IdP gets grace up to `refreshGraceSec` (default 600 s);
  an explicit refusal ends the session immediately.
- Logout clears the cookie and revokes the refresh token, but leaves
  the IdP session alone.
- The [ADR-0016](0016-cookie-auth-csrf-protection.md) CSRF guard covers
  `oidc:` principals.
- `returnTo` is accepted only for an origin in `corsAllowedOrigins`.
- Last-confirmed authority is ignored after `sessionMaxAgeMin`.
- The IdP client stays HTTP-layer-only (`auth/oidc/`, ADR-0083): the
  routes and the auth-layer renewal job call it directly; services,
  executors, runners, infra and models never import it, so the renewal
  job lives in the auth layer next to the routes rather than behind a
  port.

### Trust boundary (§12 rule 1)

The configured issuer becomes a trusted authority: whoever controls its
signing keys, or its group/role claims, controls Homer authority on that
instance. These inputs cross the boundary, each validated where named:

- `code` and `state`: validated through the state cookie, PKCE and the
  client secret.
- Tokens: signature via JWKS, `iss`, `aud`, `azp`, `exp` and `nonce`,
  checked at login and at every renewal.
- Claim values: only configured claims are read. `principalClaim` must
  be immutable at the IdP; that is the operator's responsibility.
- `returnTo`: the origin allowlist (`corsAllowedOrigins`).
- Session cookie: AEAD (AES-256-GCM); a tampered or foreign cookie is
  refused.

### Bounds (§12 rules 4–5)

- A dedicated per-IP limiter for login and callback: 60/min.
- At most 16 concurrent IdP calls; beyond that the answer is 503, and
  the call is never queued.
- IdP timeouts of 5 s and a response-size cap.
- The session cookie must fit in 4096 bytes, or the login is refused.
- The authority directory holds at most 10 000 principals.

### Secrets (§12 rule 7)

`sessionSecret`, `clientSecret` and refresh tokens stay out of argv,
logs, spans and error bodies. This ADR deliberately shows no example
secret values.

### Consequences

- Good: no token is readable by JavaScript; the browser holds only an
  `HttpOnly` cookie.
- Good: revocation takes effect within one refresh interval, with no
  page reloads.
- Good: no server-side session continuity — the encrypted cookie carries
  it, so sessions survive restarts. The persisted last-confirmed authority
  directory is not a session store: it holds no secret, its loss fails
  closed, and it is a SQLite table per
  [ADR-0020](0020-durable-state-in-sqlite.md).
- Bad: the session cookie now carries a secret, so it is encrypted.
  This **amends [ADR-0011](0011-cookie-based-console-auth.md)'s "HMAC,
  not encryption"** for the OIDC cookie only; the password cookie is
  unchanged.
- Bad: a new trust boundary — the configured issuer.
- Bad: a new dependency, Nimbus `oauth2-oidc-sdk` (Apache-2.0).

> **Amendment (2026-12-17) —** The last-confirmed authority directory is
> persisted in the SQLite table `oidc_principal_authority` and loaded
> before routes serve, so it survives a restart without a request; the
> startup load and the retention sweep are its lifecycle. A session cookie
> authenticates only: it never rebuilds or refreshes an entry. One part of
> the decision above stays interim until step 7: nothing deletes an entry
> when a renewal is refused (renewal itself is not implemented yet — a
> session past its renewal time is refused outright). Grants are always
> re-mapped through the current config. The whole flow stays
> production-unreachable until the `!<oidc>` config type arrives.
>
> Read model, as an explicit exception to ADR-0020's "no in-memory cache of
> durable state": SQLite is the durable store — rows are written at login
> and read once at boot — and between boots the directory's in-memory map
> serves every read, the way `maintenance_mode`'s live read is served by
> its in-memory flag. A revoke therefore deletes the row itself and reports
> a failed delete to its caller instead of trusting a later read to notice.

> **Amendment (2026-12-18) —** Renewal is now implemented, which supersedes
> the 2026-12-17 interim statement above and narrows the decision table's
> "deleted when a renewal is refused". A due session renews in the
> background: a successful refresh re-confirms the principal's entry with
> the refreshed claim values and re-seals the cookie. A refusal that denies
> authority — a rejected refresh, a refreshed subject that does not match
> the cookie's, a failed access rule or a claim set no mapping matches —
> deletes the entry. A refusal that does not deny authority keeps it: the
> grace window expiring, a failed directory confirmation and a renewed
> cookie over the size cap leave the row to lapse on its own. Refresh calls
> are single-flight per refresh token, keyed by the token's SHA-256, in a
> map bounded at 256 entries (in-flight calls plus a short result tail); a
> full map answers 503 and never evicts tail entries, because a late
> request replaying a rotated token would fail. While the IdP is
> unreachable a due session is admitted within its grace window, re-sealing
> that window. A refused renewal ends the session: it answers 401 and never
> falls through to a configured password session. The fall-through was
> considered and rejected — a user whose authority was just revoked at the
> IdP would stay signed in on their password session, and whether a request
> reached the renewer would decide which identity answers.

> **Amendment (2026-12-18) —** A live stream of an OIDC session ends at the
> session's next check — `renewAt`, or `graceUntil` in grace, capped at
> `sessionExp` — and the client reconnects through renewal, so a revocation
> the IdP reports ends an open stream within one refresh interval.
> Re-validating the cookie at the stream's 15 s heartbeat, and ending the
> stream only when a check is refused, was considered and rejected: a
> renewal rotates the refresh token, but an open SSE response can no
> longer set a cookie, so the browser would keep a cookie whose token the
> IdP rotated away and its next request would be refused; it would also
> put an IdP call into every open stream's heartbeat. The cost of the
> chosen rule is one reconnect per stream per `refreshIntervalSec`.

> **Amendment (2026-12-18) —** Logout spends no per-IP limiter: a shared
> ingress IP must never block sign-out, so it always clears the cookie.
> Revocations instead run at most 4 of the 16 shared IdP calls at a time;
> one beyond that is skipped with a WARN, and the session still ends and
> its cookie is cleared. Logout remembers the ended refresh token's
> SHA-256 until the cookie's `sessionExp`, and at least 60 s so a refresh
> in flight still sees it, in a set bounded at 4096 that drops expired
> entries first and then the one that expires soonest. A replayed cookie
> therefore makes no second revocation call and no renewal, and a renewal
> a logout overtook is refused, revokes the refresh token it was issued
> and keeps the directory row: the IdP's rejection of a revoked token
> never deletes the row, however late the cookie is replayed.

## Pros and Cons of the Options

### Console as public client holding tokens

- Good: the backend stays out of the redirect flow.
- Bad: the token is readable by browser JavaScript, which ADR-0011
  forbids; an XSS on a console that runs agents with credentials could
  replay it.
- Bad: the console must implement token storage, renewal and refresh
  instead of rendering a button.

### Users listed in config

- Good: no claim-mapping configuration.
- Bad: membership would be managed in two places, and the IdP could no
  longer decide who a user is.
- Bad: an unlisted user would need an explicit refusal path anyway; the
  mapping's access gate already gives that.

### Short session with full-page re-login

- Good: no refresh token to protect.
- Bad: a full-page reload every interval, and revocation waits for the
  next login.

### Server-side refresh-token store

- Good: the cookie stays small and revocation is a store delete.
- Bad: server-side session state, a new persistence boundary, and
  sessions that do not survive a restart without it.

### Ktor `ktor-server-auth-oidc` plugin

- Good: first-party Ktor integration.
- Bad: experimental; the spike found it works only with its sessions
  disabled, cannot boot while the IdP is down, builds `redirect_uri`
  from `X-Forwarded-*`, has no revocation, and would force a Ktor bump
  that reopens W-001/W-002.
- Neutral: revisit once the plugin is stable.

### Ktor `OAuth` + `java-jwt`/`jwks-rsa`

- Good: no new server-side library beyond a JWT verifier.
- Bad: hand-writing `nonce`, `azp`, discovery and refresh — the parts
  that are easy to get subtly wrong.

### pac4j

- Good: wraps Nimbus and many other mechanisms.
- Bad: its session model conflicts with Homer's cookie session, and it
  adds a second abstraction over the library we would use directly.

## More Information

- Revisit the Ktor `ktor-server-auth-oidc` plugin once it is stable.
- The [ADR-0112](0112-runtime-route-authorization-matrix.md) matrix
  rows for the three auth routes land with the routes.
- Related: [ADR-0010](0010-auth-schemes.md) (the `AuthConfig` family),
  [ADR-0011](0011-cookie-based-console-auth.md) (cookie sessions),
  [ADR-0016](0016-cookie-auth-csrf-protection.md) (CSRF),
  [ADR-0037](0037-grants-authorization.md) (grants),
  [ADR-0047](0047-security-by-design-and-threat-model.md) (security by
  design).
- Parent issue: #630 (OIDC login), step 1 of 11.
