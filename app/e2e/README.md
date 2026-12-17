# Black-box E2E suite

Dockerized end-to-end tests for the Homer backend. The suite builds the
**production image** (`app/Dockerfile --target runner`), boots it with the
fixtures in [`fixtures/`](fixtures/), and runs this Gradle module's JUnit
tests against it over real HTTP — real Netty, real subprocesses, real SQLite.
Building the image on every run is intentional: the suite doubles as the
always-on "does the production Dockerfile still build" gate.

## Design

- **Black box by design.** The module has **no `:app` dependency**. Response
  shapes are re-declared as minimal DTOs in
  [`src/test/kotlin/homer/e2e/support/Dto.kt`](src/test/kotlin/homer/e2e/support/Dto.kt)
  and decoded with `ignoreUnknownKeys = true`. Reusing the `:app` models
  would let a serialization regression hide — both sides would share the bug.
- **Self-skipping, except in its own image.** Every test class extends
  `E2eTestBase`, which needs `E2E_BASE_URL`. Without it, plain
  `./gradlew check` (unit-test CI, pre-commit) skips the suite and Gradle
  warns that it did. The runner image (`app/e2e/Dockerfile`) sets
  `E2E_REQUIRED=true`, so there a missing `E2E_BASE_URL` fails every class
  instead of passing a suite that tested nothing.
- **No sleep-and-assert.** Async state is always polled (`Awaits.awaitStatus`,
  30 s timeout / 250 ms interval); SSE assertions subscribe **before**
  triggering (`SseCollector`).
- **The auth boundary is swept end to end.** `AuthBoundaryTest` drives every
  operator resource family (process, question, dispatch, continuation,
  artifacts, agent run, agent files) through the live server twice: with no credential at
  all, which must be `401`, and with a bearer token granted on another agent.
  On routes scoped to one resource that token must get `404` — indistinguishable
  from not-found (ADR-0047 rule 3), never `403`. The family-level list endpoints
  (`/status/all`, `/questions`, `/dispatches`, `/continuations`) instead answer
  `200` with the other agent's rows filtered out; `/artifacts/list?processId=` is
  scoped to one process, so it answers the same `404` as the single-resource
  routes. The callback-domain `401` is `WhoamiTest`'s. ADR-0112 makes
  `ROUTE_AUTHZ` the enforced per-route inventory: a new route fails until it has
  a row. On top of that matrix, `AuthBoundaryTest` is the black-box sample over
  families — a new resource family must extend it. Password, HMAC and
  session/CSRF coverage stays excluded: exercising those schemes needs a compose
  profile that configures them, which the suite deliberately does not add.
- **Excluded on purpose:** Claude, Codex, opencode and LangGraph commands — the
  runner image ships all four toolchains (Claude CLI, Codex CLI, opencode CLI,
  `homer_langgraph`), but running them needs LLM credentials at run time, which
  the suite doesn't provision — and
  cron (1-minute granularity makes it flaky). The `/mcp` endpoint itself *is*
  covered — it is plain HTTP and needs no Claude. The read-only
  `GET /api/v1/agents/{name}/langgraph` inspect endpoint also needs no
  credentials and is covered by `LangGraphInspectTest` against graph modules
  the `langgraph-*` fixture agents ship; running a LangGraph command stays
  excluded. `/llm-events` is covered only for
  its `404` path (non-LLM commands); LLM command streaming stays excluded.
  The workspace purge sweep is excluded for the same reason as cron: the sweep
  runs on a 60-second tick against minute-granularity `purgeAfter` /
  `retain.recordFor` durations, which makes a black-box wait-and-assert flaky.
  Its lifecycle coverage lives in `WorkspacePurgeServiceTest` /
  `ProcessRepositoryTest`. Two of the seven pre-start failure causes are
  excluded for the same flakiness reason: the claim timeout and the full
  claim queue need a claim that is accepted but never answered — a timing
  race, not a black-box assertion. Their sentences are pinned by
  `PreStartFailureReasonTest` and the executor tests, and so is the sixth
  cause's: the fallback lock-wait refusal (`onMaxParallelRuns: REJECT`, the
  waiters capped at `maxParallelRuns`) stores the lock-wait sentence no e2e
  fixture exercises — the `lock-queue-cap` fixture sets `maxQueuedRuns: 0`,
  so its surplus waiter shares the slot queue's counter and stores the
  wait-queue sentence instead. The other four causes and the withholding
  of the blocking run's id from a caller who cannot see it are covered
  (`ConcurrencyAndLimitsTest`, `ProcessIsolationTest`). The full wait queue
  is covered without a saturation race through that fixture, so the surplus
  waiter is the first one and the refusal is deterministic once the holder
  is `WORKING`. An agent reload that concurrent reloads overtake eight times is
  a timing race, and the log tail after a server restart needs the stack
  restarted mid-suite, so neither is black-box testable; `AgentsServiceTest`
  and `LogTailServiceTest` guard them. The refusals of a symlinked artifacts
  directory need a symlink planted inside a run's workspace in place of the
  directory Homer created, so they are not black-box tested either;
  `ArtifactServiceTest`, `LogTailServiceTest`, `LlmEventStreamServiceTest`,
  `LangGraphRunStatusServiceTest` and `ContinuationServiceTest` guard them.
- **External pull-mode runners are covered; ssh and kubernetes are not.**
  `ExternalRunnerTest` runs against two real `homer-runner` containers
  (`homer-runner` serving `e2e-external`, `homer-runner-crash` serving
  `e2e-crash`) registered with the fixture config's `e2e-ext` external
  domain. Both share the backend's network namespace, so they reach it on
  loopback `http://127.0.0.1:8080` without TLS. `RunnerCmdTest` only
  exercises `runner: local`; ssh and kubernetes runners aren't exercised by
  this suite. Runner selection by `runnerTags` against the local runner is
  covered by `RunnerSelectionTest`: the fixture config tags it via
  `server.localRunner.tags`. Runner affinity (ADR-0099) is covered by
  `RunnerAffinityTest` against two more instances of one domain
  (`homer-runner-affinity-a` / `-b`, tag `e2e-affinity`, concurrency 1 each):
  a two-step flow must land both steps on one of them, and an agent with no
  `runnerAffinity` on the same tag must still run.

## Running

Image builds resolve dependencies from Maven Central; no credentials are
needed. Stack topology (services, volumes, ports): [DOCKER.md § E2E test
stack](../../DOCKER.md#e2e-test-stack).

```bash
# Full run, exactly like CI (from the repo root). `compose run` starts the
# backend (healthcheck-gated) and returns the runner's exit code directly —
# `up --exit-code-from` does not reliably abort with the one-shot
# fixtures-init service in the stack.
docker compose -f docker-compose.e2e.yml build
docker compose -f docker-compose.e2e.yml run --name homer-e2e-runner e2e-runner
docker compose -f docker-compose.e2e.yml down -v

# Fast dev loop — backend and runners in docker, tests from the host / IDE:
# (18080 is the default host port; override by setting E2E_BACKEND_PORT
# before `up` and updating E2E_BASE_URL below to match)
docker compose -f docker-compose.e2e.yml up -d --build homer-backend homer-runner homer-runner-crash \
  homer-runner-affinity-a homer-runner-affinity-b
E2E_BASE_URL=http://localhost:18080 E2E_TOKEN=e2e-token-0123456789abcdef0123456789 \
  JAVA_HOME=<path to a JDK 25> app/gradlew -p app :e2e:test

# The crash test kills homer-runner-crash for good (restart: "no") —
# recreate it before rerunning ExternalRunnerTest:
docker compose -f docker-compose.e2e.yml up -d --force-recreate homer-runner-crash

# homer-runner logs go to the container output:
docker compose -f docker-compose.e2e.yml logs homer-runner homer-runner-crash

# Server log (also on `docker logs homer-e2e-backend`):
docker exec homer-e2e-backend tail -f /app/workspace/app.log

# Per-request access log — the one to check for 4xx debugging:
docker exec homer-e2e-backend tail -f /app/workspace/api.log
```

`docker compose down -v` drops the named agents/workspace volumes — every
`up` starts from a pristine SQLite database and fresh fixture agents.
Tests must still not assume process ids start at 1.

## Fixtures

`fixtures/config/config.json` runs the server with deliberately small limits
(256 KiB request bodies, 64 KiB artifacts) so limit tests are cheap — but a
deliberately *large* `rateLimit` **and** `perCallerRateLimit`: the suite polls
statuses every 250 ms on a single bearer identity, and the default budgets
(1000/min global, 300/min per caller) starve a run. The
`globalEnv.PATH` entry pins `PATH` to a deterministic minimal value
(`/usr/local/bin:/usr/bin:/bin`), overriding the container's inherited
`PATH` — it is not load-bearing for `homer-ask` discovery: the workspace
env always has a `PATH` (`parentEnvAllowlist` defaults to it) even without
this entry, so deleting it would not break the questions/dispatch agents.
`agentSysEnvAllowlist` lists `CONFIG_PATH`, a variable the compose stack sets on
the backend, so `AgentCatalogTest` can write an agent that references it with
`@SYSENV:` next to one naming the unlisted `JAVA_OPTS`, which is refused.

`fixtures/agents/` holds one purpose-built agent per behavior under test
(happy path, failure, locks, inputs, artifacts, questions, runnerCmd, …).
`StatusQueryTest`'s `/api/v1/costs*` coverage doesn't need a dedicated
fixture — it reuses the generic `echo` agent (`seedRuns()`) to generate
spend history. Agent CRUD
tests write to the agents volume at runtime — which is why the compose stack
copies fixtures into a named volume instead of bind-mounting the checkout.
