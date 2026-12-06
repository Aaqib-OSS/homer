---
status: accepted
date: 2026-12-06
deciders: Homer maintainers
consulted: ADR-0048, ADR-0064
---

# ADR-0118: Time sources name their unit; elapsed time is measured monotonically

## Context and Problem Statement

Injected time had accumulated under one name and two units: constructor parameters named `clock`
returned epoch **milliseconds** in most classes but epoch **seconds** in two services, and a reader
could not tell from a parameter what it returned. Separately, the local shell executor's completion
wait loop derived its deadline from wall-clock time (`System.currentTimeMillis()`), so a clock step
(NTP sync, VM resume) could end a command's wait early — killing a running command as timed out — or
stretch it past its timeout. The convention that came out of fixing both lives only in the issue
that asked for it, so the next injected time source has nothing in-repo to follow.

## Decision Drivers

- A parameter's name is its only contract at a call site; a unit a reader must guess is a unit a
  caller can get wrong, and a wrong unit silently stretches or shortens every TTL and deadline.
- Deadlines that bound a wait must not move when the wall clock moves; elapsed time needs a
  monotonic source, epoch instants need the wall clock.
- The convention constrains future work (every new injected time source) and would otherwise live
  only in a closed issue.

## Considered Options

- **Keep `clock`** as the universal name and document each parameter's unit in its KDoc.
- **Name epoch sources by their unit (`nowMs`/`nowSec`); measure intervals on `TimeSource.Monotonic`**, keeping `kotlinx.datetime.Clock`-typed parameters as they are.

## Decision Outcome

Chosen option: **"Name epoch sources by their unit (`nowMs`/`nowSec`); measure intervals on
`TimeSource.Monotonic`"**, because the name then carries the unit to every call site without a doc
lookup, and the epoch-vs-monotonic split puts each wait's deadline on a clock the wall cannot move.

- A `() -> Long` time source is named for its unit: `nowMs` (epoch milliseconds) or `nowSec` (epoch
  seconds). Every such `clock` is renamed; a new one takes the unit name from the start.
- A `kotlinx.datetime.Clock`-typed parameter keeps its name: the type carries no ambiguity and the
  interface has no unit to hide (`CostMeter` stays as it is).
- Measuring an interval — a wait loop, a budget, an age — uses `kotlin.time.TimeSource`
  (`TimeSource.Monotonic`), injected for tests as in `SftpDownloadBudget` and
  `LocalShellExecutor`. Epoch deltas are acceptable only where both stamps come from the same
  injected epoch source, never from `System.currentTimeMillis()` against one of them.

### Consequences

- Good: a wrong-unit call site is visible in the diff as a name mismatch instead of a behaviour bug.
- Good: wait and timeout bounds survive NTP steps and VM suspends.
- Bad: two time idioms coexist; an editor must pick the right one (epoch instant vs. elapsed).
- Bad: existing `clock`-named locals that are not `() -> Long` sources are left alone — the rule
  binds injected time sources, not every time-telling expression.

## More Information

The convention was settled while standardising the names and fixing the local wait loop (issue
#573); the wait-loop fix itself is the availability bound proven by its wall-clock-jump tests.
