---
status: accepted
date: 2026-12-20
deciders: Homer maintainers
consulted: ADR-0047, ADR-0016
---

# ADR-0121: A console SSE stream is bound to the instance it opened on

## Context and Problem Statement

The console can hold several Homer instances — one per operator's backend —
each with its own base URL, auth mode and bearer token
(`lib/instances/store`). `openStream` fixed a stream's URL from the active
instance once, but every later connection (a `reconnect()`, or a
`visibilitychange` / `online` re-arm) rebuilt the `Authorization` header and
the `credentials` mode from whichever instance was active *at that moment*.
A dead stream opened against instance A and re-armed after the user switched
to instance B went to A's URL carrying B's bearer token, and A's operator
receives a credential for B. Instances are run by different operators, so
this crosses the principals boundary (CWE-522, [ADR-0047](0047-security-by-design-and-threat-model.md)).

## Considered Options

- **Bind and close.** URL, credentials mode and token identity all come from
  the instance the stream opened on, looked up by id at every connect; when
  that instance is removed or is no longer active, the stream closes
  permanently and never re-arms.
- **Re-target at reconnect.** Keep the stream alive and rebuild both the URL
  and the credentials from the now-active instance on every (re)open.

## Decision Outcome

Chosen option: **bind and close.** The token is still read fresh by id at
every connect, so a rotation within the bound instance keeps working without
a re-subscription. Removal or deactivation of the bound instance takes the
stream to the same terminal state a fatal error produces: closed, listeners
removed, no further request.

The rejected alternative was refused because a stream that follows the
active instance pairs one operator's URL with another operator's credential
whenever a switch races a re-arm — exactly the defect this decision closes.
Reading both from one "current" instance does not make the pairing safe; it
only makes it change over time.

### Consequences

- A stream hook must include `activeInstanceId` (`useActiveInstanceId()`) in
  its effect deps: without it, a switch leaves the stream subscribed but
  closed, and the mounted view stops updating until it remounts. The global
  streams and `useProcessLogStream` / `useLlmEventStream` carry the dep.
- A page left open across an instance switch shows the old instance's data
  until its queries refetch; the switch itself clears the React Query cache.

## More Information

- [ADR-0047](0047-security-by-design-and-threat-model.md) — principals are a
  boundary; the denial path is pinned by tests in `console/lib/api/sse.test.ts`
  and `console/lib/api/streams.test.*`.
- [ADR-0016](0016-cookie-auth-csrf-protection.md) — every SSE (re)open still
  carries the CSRF header.
- The operator-facing contract is stated in `console/CLAUDE.md`
  (§ Data flow, § Authentication); `console/lib/api/sse.ts` implements it.
