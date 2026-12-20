# Backend CLAUDE.md

Backend-dev guide for the Kotlin/Ktor orchestrator. Project-wide rules (commit hygiene, tests,
ADRs, changelog, docs, schema sync, security) live in the root [`../CLAUDE.md`](../CLAUDE.md) and
apply here too.

User-facing docs — don't duplicate their content here: [`README.md`](README.md) (API reference),
[`AGENT.md`](AGENT.md) (agent format), [`SERVER.md`](SERVER.md) (config), [`../CHANGELOG.md`](../CHANGELOG.md)
(deltas), [`../docs/adr/`](../docs/adr/) (decisions). The nearer `CLAUDE.md` auto-loads when you read
files in a package; root §9 maps each subsystem guide to the surface it is canonical for.

## Stack

- **Kotlin 2.4.21** on **JDK 25** (pin `JAVA_HOME` — see root §5).
- **Ktor 3.5.0** (Netty) server + client, pinned ([W-001](../docs/workarounds.md)).
- kotlinx.serialization JSON, kaml YAML, Koin DI, kotlinx.coroutines, OpenTelemetry with the Langfuse
  exporter, JsonPath, JUnit + MockK + Ktor test-host. Versions for everything but the two pins:
  [`gradle/libs.versions.toml`](gradle/libs.versions.toml).

## Layered architecture

```
HTTP API     Application.kt + its configureXxx files + routes (Ktor + bearer auth)
Services     AgentsService · AgentRunStarter · AgentSubRunStarter · DerivedRunStarter · RunPreflight · StartAdmission · ProcessManager · ProcessTransitionEffects · CostMeter · CooldownGate · MaintenanceModeService · StartupReconciliation · InterruptedRunReconciler · ArtifactService · LogTailService · LlmEventStreamService · ProcessEventBroadcaster · CronSchedulerService · WorkspacePurgeService · QuestionsService · RunMessagesService · DispatchTargetGate · DispatchRecordService · DispatchService · DispatchGroupService · ContinuationRegistrationGate · ContinuationResultReader · ContinuationFireService · ContinuationService · ContinuationStartService · HookFireService · HookService · McpAgentTools · McpRunOutcome · LangGraphInspectService · LangGraphRunStatusService · Authorizer
Execution    ProcessExecutor · AgentExecutor · CommandExecutorFactory · RunInputCap · ProcessTerminalCleanup · RunnerRegistry · RunnerClaimQueue · ExternalRunnerDomain · ExternalRunnerInstance · RunnerStatusReport · LockManager · ParallelRunsManager
Executors    CmdExecutor · ScriptExecutor · LlmHarnessExecutor (+ ClaudeHarness · CodexHarness · OpencodeHarness) · LlmCommandExecutors · RunAgentExecutor · LangGraphExecutor · RunnerCmdExecutor
Infra        ShellExecutor · Workspace · WorkspaceEnvConfig · FileOperations · ResultToEnvMapper · SysEnvResolver · TelemetryService · LangfuseClient
```

A file's layer is the diagram row naming a type it declares or implements, else its package
("Architecture tests"). Every type ADR-0083 moved between rows, with the reason it belongs where it
is, is recorded in
[ADR-0083](../docs/adr/0083-backend-layers-through-ports-and-packages.md); a type is never
reclassified only to silence a Konsist finding.

### Directory layout

```
app/src/main/kotlin/homer/app/   Application.kt (main, configureServer, configureRouting, shutdown
                                 drain); ConfigValidation.kt (startup @SYSENV resolution, validate*/
                                 warnOn*); AuthWiring.kt (auth providers, configureAuth);
                                 HttpPlugins.kt (CORS, security headers, access log, StatusPages,
                                 apiJson); RateLimiting.kt (limiter keys, body limits); Redaction.kt ·
                                 ResponseMapping.kt (secret redaction; ProcessInfo, Dispatch,
                                 Continuation, Question → response DTO); routes/ (one file per
                                 resource, mounted in order by apiV1Routes in SecuredRoutes.kt;
                                 run-start handlers in RunHandlers.kt; ApiDeps, the wiring root,
                                 plus the per-file dependency classes in RouteDeps.kt); auth/ (session, CSRF;
                                 oidc/ — login/callback, session provider, authority directory,
                                 claim gate, IdP client);
                                 models/ (Agent · AppConfig · Command · *Response DTOs; the
                                 run's domain types ProcessInfo · ExecutionInfo · ProcessStatus;
                                 the parameter objects several layers pass — NewRunRecord ·
                                 RunStartRequest · ProcessListQuery, callbacks included);
                                 services/ (the Services layer: one file per service above, the
                                 support code that calls one, persistence/); infra/ (the Infra layer:
                                 its implementations and the support code below it); runners/ (runner
                                 contract; local · ssh · kubernetes · queue · external);
                                 executors/ (orchestration: Process, ProcessExecutor, AgentExecutor,
                                 the lock and slot gates, the ports Execution declares; + one
                                 executor per command type); di/ · config/ · exceptions/
app/src/test/kotlin/homer/app/   Mirrors the production packages (root §6); routes/ holds one
                                 <File>Test per route file, fixtures/ the reusable builders
app/src/test/resources/          logback-test.xml (console-only, so tests never create api.log);
                                 claude/ and llm/<id>/ hold captured or documented CLI streams
```

Fixtures are inline `"""…"""` strings, except `claude/` (real CLI captures named for the CLI's
`major.minor` — patch-qualified, e.g. `cli-2.1.318-stream.jsonl`, when that name is taken
— scrubbed to `test-*`) and `llm/<id>/` (one directory per harness; Codex and opencode written from
their documented JSON schemas, ADR-0070); a CLI bump adds a capture, never edits an inline string
([ADR-0057](../docs/adr/0057-claude-output-modelled-only-where-read.md)). Property-based tests use
kotest-property inside a plain JUnit test (`checkAll` in `runTest`, no Kotest engine).

## Key service responsibilities

One line per service: what it owns, plus the ADR holding the reasoning. Only the constraints an
editor could break without noticing are spelled out, each marked `Constraint:`.
A `Constraint:` bullet ends with `Enforced by` and the backticked `Class#test name` of the test (in `:app`, `:architecture`, `:homer-runner`, `:runner-protocol` or `agentdebug`) that fails
when it is broken (a bare `Class` names a whole class; several are joined by `,` or `and`), and a constraint no test
fails on gets one first; `ConstraintsNameTheirTestsTest` fails on a bullet that names none or names one that does not exist.

- **`AgentsService`** — loads agent definitions from `agentsSearchPath`; `reload()` rescans it recursively and emits the `agent.reload` SSE diff. ADR-0068.
- **`AgentRunStarter`** — call-independent core of starting a run (span, `RunPreflight`'s cycle/depth/cost-cap/cooldown checks, `StartAdmission`'s gate, create → execute), shared by the HTTP route, the MCP tools, `CronSchedulerService` and the manual retry, resume and debug paths (`startReplay`/`startDebug`). ADR-0050, ADR-0008, ADR-0007.
- **`RunPreflight`** — the refusals every start runs before a run's row exists: invocation cycle, then depth, then the `CostMeter` cap, then the cooldown, the keyed one after the start resolved its inputs. ADR-0008, ADR-0035, ADR-0051, ADR-0106.
  - **Constraint:** the checks stay in that order, and the keyed cooldown stays after input resolution — an earlier key is rendered from inputs the run has not resolved. Enforced by `AgentRunStarterTest#a bypassing start still runs the cycle, depth, cost-cap and cooldown checks`, `AgentRunStarterTest#a keyed cooldown is checked after the inputs are resolved, and its key reaches the row` and `AgentRunStarterTest#a keyless cooldown is still checked before the inputs are resolved`.
- **`StartAdmission`** — how a start is let in: `gated(...)`'s park-and-release behind the maintenance gate, plus `admittedByLiveParent`, which admits a start from its server-derived parent's own row. ADR-0092, ADR-0102.
  - **Constraint:** the admitted flag short-circuits before the row read, so a caller-supplied parent admits no start and probes no row (root section 12 rule 3). Enforced by `AgentRunStarterTest#a server-derived start runs with the mode off without reading the parent row`, `AgentRunStarterTest#a caller-supplied parent is refused by the drain without probing its row` and `MaintenanceStartGateTest#a start naming a live WORKING parent through the header still parks`.
- **`ProcessManager`** — the process FSM (`CREATED → WORKING → FINISHED/FAILED/KILLED`, plus `UNKNOWN` for restart-interrupted runs) over history and executions; **SQLite-backed via `ProcessRepository`**, terminal-first eviction, the live `Job` its one non-durable field. What its status writes owe the rest of the process — the hook rows to fire, and clearing an evicted run's questions — is the `ProcessTransitionEffects` port, so the FSM names no service above it. ADR-0020, [`services/persistence/CLAUDE.md`](app/src/main/kotlin/homer/app/services/persistence/CLAUDE.md).
- **`CostMeter`** — the soft spend caps (`costLimits`) over the durable `cost_entries` ledger: `checkCaps` before a run, `recordCost` after a priced LLM attempt, the cost API's statistics. ADR-0035, ADR-0007.
- **`AgentSubRunStarter`** — the `SubRunStarter` port `RunAgentExecutor` starts a `!<agent>` hop through: target from `AgentsService`, hop gate and flow root from `Authorizer`, start from `AgentRunStarter`. ADR-0030.
- **`RunInputCap`** — the per-run `server.maxInputBytes` bound the run funnel enforces before any row exists, measured through `RunInputBytes`. ADR-0047 rule 4 (CWE-770).
  - **Constraint:** a refusal carries the two sizes only, never an input key or value. Enforced by `RunInputCapTest#enforce refuses one byte over the cap naming both sizes and no value` and `ProcessExecutorTest#CWE-770 inputs over maxInputBytes are refused before any row is written`.
- **`ProcessTerminalCleanup`** — what every terminal exit tells the run's collaborators: expire its questions, close its inbox, then fire the completion continuation off the committed status. ADR-0023, ADR-0097.
  - **Constraint:** the order is fixed, and a failure in either later step is logged screened and class-only — it never reaches the status or stops the release. Enforced by `ProcessTerminalCleanupTest#release expires questions, closes the inbox and fires the continuation in that order`, `ProcessTerminalCleanupTest#a failing inbox close is screened, and the continuation still fires` and `ProcessTerminalCleanupTest#a failing continuation is caught and screened, and the release returns`.
- **`LlmCommandExecutors`** — the LLM family's dispatch (ADR-0070): one `LlmHarnessExecutor` per harness adapter, chosen by the command's kind; `create` builds the three from the shared collaborators and `LlmHarnessConfig`.
- **`CooldownGate`** — the pre-flight cooldown refusal before a run is created; the bound itself lives in `ProcessRepository.obtainProcessId`'s INSERT transaction, sharing `CooldownDecision` so the two cannot drift. ADR-0051.
  - **Constraint:** retry, resume and debug drop `afterFailure` before the gate (`Agent.withoutFailureBackoff()`), so a person unblocking or investigating a failed run is never held back by a failure backoff, while `minInterval` and its rendered `key` still refuse them — a retry or resume renders the `key` from the source run's stored-secret snapshot (unioned with the current flags), so a key naming a then-secret input fails before any row exists, and a debug start renders it from the current agent definition. Enforced by `AgentRunStarterTest#an afterFailure cooldown refuses a start but not a retry, a resume or a debug run`, `AgentRunStarterTest#a replay key naming a then-secret input is refused before any row exists` and `CooldownEndpointTest#an agent start is refused with 429 inside the afterFailure window while a retry is admitted`.
- **`MaintenanceModeService`** — the admin maintenance flag (`isEnabled()`, `setEnabled()` persisted to `server_meta`, `queueDepth()`, `awaitRelease(owner)`) and `gated(owner, admitted) { start }`, the park-and-release protocol every start path runs through — every entry point converges on `AgentRunStarter` (HTTP, MCP, `!<agent>` hops, dispatches, continuations, hook fires, and the manual retry, resume and debug paths through `startReplay`/`startDebug`), so the one gate covers them all and a new start path must not be added without it. `CronSchedulerService` reads the flag to skip its tick. ADR-0092.
  - **Constraint:** an **admitted** start (`admitted = true`) skips the queue — it belongs to a run the window already let in (a `!<agent>` hop, a dispatch, a continuation fire, a hook fire), and parking it would leave that run unable to finish — but runs the same preflight; only the paths that derive the parent themselves (`AgentSubRunStarter` and `DerivedRunStarter`, the latter behind the dispatch, continuation-fire and hook-fire paths) pass the flag, every other start parks. Enforced by `AgentRunStarterTest#a server-derived start whose parent is still WORKING runs without parking`, `AgentRunStarterTest#a bypassing start still runs the cycle, depth, cost-cap and cooldown checks`, `AgentSubRunStarterTest#a hop marks its parent as server-derived so a live parent admits it`, `DerivedRunStarterTest`, `ContinuationFireServiceTest#a fire's parent link is the origin run, with the flag the maintenance gate reads` and `HookFireServiceTest#fire starts the target as the triggering run's owner and settles the row dispatched`.
  - **Constraint:** the gate runs **before** `AgentRunStarter`'s preflight, so a released start re-runs the cycle, depth, cost-cap and cooldown checks and resolves its inputs **at dequeue, not at enqueue** — moving the call below them starts a run on a stale decision and creates its process row while parked. Enforced by `AgentRunStarterTest#preflight runs at dequeue, not at enqueue`.
  - **Constraint:** `admitted` comes from the **parent run's own row** (`ProcessRecordReads.getProcessStatus`) on a path that derived that parent itself — never from a caller-supplied `X-Homer-Parent-Process-Id` header, never from the id alone — and the flag short-circuits **before** the read, so naming a parent admits no start and probes no row the caller cannot see (root §12 rule 3). Enforced by `AgentRunStarterTest#a start whose server-derived parent has ended parks as before`, `MaintenanceStartGateTest#a start naming a live WORKING parent through the header still parks` and `AgentRunStarterTest#a caller-supplied parent is refused by the drain without probing its row`.
  - **Constraint:** the total, per-principal and wait bounds are `server.maintenance` config, not constants; a shed or expired start leaves no process row and names no input value. Enforced by `MaintenanceModeServiceTest#a start past the total cap is shed`, `MaintenanceModeServiceTest#a start that outlives the wait bound leaves the queue and fails`, `AgentRunStarterTest#a start the queue sheds creates no run`, `AgentRunStarterTest#a shed or expired start names no input value` and `MaintenanceModeServiceTest#one caller filling its share does not block another caller`.
  - **Constraint:** the shutdown drain reuses the gate (ADR-0102): an admitted start whose parent is still `WORKING` runs, an unadmitted one is **refused with `ServerDrainingException` (`503`), never parked** (it could only end `UNKNOWN`, ADR-0047 rule 5), and `stop()` still runs before the drain. Waiters are released **in the drain's own loop** (take a release slot, complete the waiter's `released`, then await its run off the loop), never by handing each waiter a coroutine to race for a slot — arrival order within one drain is the point — and a slot is held until the released start's run exists, which bounds the flood at the runners. Enforced by `AgentRunStarterTest#a start whose parent has ended is refused by the drain, never parked`, `MaintenanceModeServiceTest#waiters are released in arrival order`, `MaintenanceModeServiceTest#release keeps at most releaseConcurrency starts in flight`, `MaintenanceShutdownWiringTest#the shutdown drain stops the maintenance mode service`, `AgentRunStarterTest#a server-derived start whose parent is still WORKING runs during the drain`, `MaintenanceShutdownWiringTest#the drain joins the run jobs before the runner consumers are stopped` and `MaintenanceModeServiceTest#a released start holds its release slot until its start returns`.
- **`StartupReconciliation`** — runs once before traffic, in one order: the restart-interrupted sweep (`InterruptedRunReconciler`) first, then dispatch, continuation and hook recovery — mid-fire rows settled, the PENDING ones whose trigger already happened fired, and the hook rows the sweep recorded handed over before the replay.
- **`InterruptedRunReconciler`** — the sweep's half of boot reconciliation: `CREATED`/`WORKING` runs to `UNKNOWN`, their OPEN questions expired, their QUEUED messages undelivered, every `UNKNOWN` row still missing purge times has them stamped from its agent's current `workspace`, and an evicted-workspace delete claim the crash left in flight released. ADR-0020, ADR-0048, ADR-0097.
- **`McpAgentTools`** — the per-agent `/mcp` tools: the exposure filter (`agent.mcp.enabled`), the tool input schema (HEADER params excluded, the reserved `_wait` injected) and the handler that starts the run. ADR-0018, ADR-0071.
- **`McpRunOutcome`** — what an MCP-started run reports back: `{runId, status}` right away, or — when the caller passed `_wait` — the final status, cost and artifacts, from a status event merged with a 2 s poll. ADR-0018.
- **`LockManager`** — the three `onCollision` strategies (`WAIT`, `SKIP_CURRENT`, `KILL_OLD_RUN_CURRENT`); `Process` takes the lock **before** the parallel-run slot (ADR-0104), so `acquireLock` only *decides* the collision — it returns the `LockGrant` a `KILL_OLD_RUN_CURRENT` displaced, and `killDisplaced` kills it once the new run holds a slot; a `WAIT` run takes its lock-wait ticket (`ParallelRunsManager.enterLockWait`) inside the mutex, before it enqueues, and frees it however the wait ends.
  - **Constraint:** `releaseLock` warns on unknown-lock and non-holder releases — don't silence that warning, it masks real bugs. Runs a `KILL_OLD_RUN_CURRENT` handover superseded or displaced release silently. Enforced by `LockManagerTest#releaseLock warns when the lock is unknown`, `LockManagerTest#releaseLock warns when the releasing process does not hold the lock`, `LockManagerTest#a superseded replacement releases without the not-a-holder warning` and `LockManagerTest#a displaced holder releases after the handover without the not-a-holder warning`.
- **`ParallelRunsManager`** — per-agent slot limiter (`maxParallelRuns`, `WAIT` | `REJECT`); under `WAIT`, `maxQueuedRuns` bounds suspended waiters and a surplus run fails fast (the start still returns `200`; the run ends `FAILED`); `enterLockWait` bounds lock-parked runs the same way (ADR-0104). ADR-0029.
  - **Constraint:** `releaseSlot` takes the exact `Semaphore` returned by `acquireSlot`, and the waiter counter is captured, not re-looked-up — a concurrent `AgentsService.reload()` would otherwise lose the reference or misdirect the decrement. The same holds for a lock-wait ticket, which captures its counter and is idempotent to close. Enforced by `DefaultParallelRunsManagerTest#a slot held across a reload is released to its own semaphore, not the fresh one`, `DefaultParallelRunsManagerTest#a queued run that outlives a reload decrements the counter it incremented` and `DefaultParallelRunsManagerTest#closing a lock-wait ticket twice frees one place, and a reload does not misdirect it`.
- **`OtelTelemetryService`** — thin wrapper over OpenTelemetry; depend on the `TelemetryService` interface in DI. The Langfuse exporter declares OTLP ingestion version 4 (`x-langfuse-ingestion-version`), and `LangfuseTraceAttributesSpanProcessor` copies the run's `langfuse.trace.name` / `langfuse.trace.tags` from each span's parent at `onStart` (Langfuse v4 keeps no trace record). ADR-0050.
  - **Constraint:** the processor copies **only** those two keys, never the parent's attributes as a whole, and `onStart` must not throw — it runs inside the SDK's span-start path. It is registered before the `BatchSpanProcessor` by convention; with today's processor the order is not observable. Enforced by `LangfuseTraceAttributesSpanProcessorTest#no other parent attribute is copied`, `LangfuseTraceAttributesSpanProcessorTest#an unreadable parent neither fails the span start nor blocks the export` and `OtelTelemetryServiceTest#a child span of a stamped root is exported with the trace name and tags`.
- **`ArtifactService`** — streams a run's artifact capped at `maxArtifactBytes` (`X-File-Complete: false` while it runs); rejects `..` and symlinked artifacts dirs.
- **`LogTailService`** — resolves and tails the stdout/stderr file for a `(processId, cmdIndex, stream)` until the process ends (`RunLiveness`, shared with `LlmEventStreamService`); refuses symlinked, hard-linked or non-regular files at every open (`DescriptorOpen`: checked on the opened descriptor, never blocking on a FIFO) and a symlinked artifacts dir. `GET /api/v1/stream/processes/{id}/logs`.
- **`LlmEventStreamService`** — per-subscriber tail of an LLM harness command's stdout, translated by a per-tail `translator()` and redacted with the run's `SecretRedactor`; live and finished runs, cursor resume. `GET /api/v1/stream/processes/{id}/llm-events`. ADR-0070, ADR-0052.
- **`QuestionsService`** — operator questions asked by running commands plus the per-process callback-token registry. Question state is **SQLite-backed via `QuestionsRepository`**; tokens, wait counts and the answer-wait deferreds stay in memory. ADR-0019, ADR-0020.
- **`RunMessagesService`** — per-run inbox: operators send, the running command lists and takes. The run-end close goes through the `RunMessageExpiry` port, and `StartupReconciliation` sweeps leftovers on boot. ADR-0097.
- **`DispatchTargetGate`** — the registration gates a single dispatch, a grouped dispatch and — through `ContinuationRegistrationGate`, which builds the continuation's own row — a continuation share: authorized, opted-in and dispatchable target, satisfiable inputs (inherited ones count, ADR-0101) and a positive TTL, plus the rows the two dispatch create paths write and the answer the ADR-0052 snapshot masks — one Koin single, so the paths cannot drift. ADR-0021, ADR-0109.
- **`DispatchRecordService`** — the registration and row-administration half of ask-and-dispatch: `create`, the cancel/read/page outlets, `findByQuestionIds`, both `maskedAnswer` overloads and the TTL/retention sweeps; the fire side stays on `DispatchService`. ADR-0021.
- **`DispatchService`** — ask-and-dispatch's fire half: a question plus a target agent and parameters, fired (via `AgentRunStarter`) after the operator answers; PENDING dispatches cancel and TTL-sweep. **SQLite-backed via `DispatchRepository`**; dispatch-bound questions carry `dispatch_bound = 1`. The registration and row-administration half is `DispatchRecordService`, and the origin/target gates the two share are `DispatchTargetGate`. ADR-0021.
- **`DispatchGroupService`** — grouped ask-and-dispatch: N questions with one target that fires once after every answer (a GROUP `dispatches` row plus the ordered `dispatch_group_questions` members); `create` runs the same gates as `DispatchRecordService.create` through the shared `DispatchTargetGate`, and the fire gate lives in `DispatchService.fire`. ADR-0109.
- **`DerivedRunStarter`** — the starts whose parent the server derives: the target re-check of a claimed record (`checkTarget`), the origin inputs a fire inherits (ADR-0101), the flow-root gate on the owner (ADR-0058) and the start itself, shared by the dispatch, continuation and hook paths and always passing `serverDerivedParent = true` so a live parent admits it. ADR-0092, ADR-0022.
  - **Constraint:** the flow-root id a start carries is gated on the owner's visibility (`visibleOriginRootProcessId` / `visibleRootProcessId`), never the id alone — a root the owner cannot see is dropped, never replaced by the origin's own id (CWE-200). Enforced by `DerivedRunStarterTest#startInheriting drops a flow root the owner cannot see and keeps a visible one` and `DerivedRunStarterTest#startHook extends the declaring agent's chain and drops a foreign flow root`.
- **`ContinuationRegistrationGate`** — runs the shared `DispatchTargetGate.check` over a continuation's registration before its row is written, plus the join's `maxJoinSubs` and the ADR-0052 secret snapshot. ADR-0023, ADR-0026.
- **`ContinuationResultReader`** — the resume payload a fire carries: the watched run's last stdout through its `resultTransformer`, read bounded and refusing a linked artifact, or a minted `ResultRef` past the inline cap. ADR-0025, ADR-0026.
- **`ContinuationFireService`** — claims a due continuation, re-checks and starts its target through `DerivedRunStarter` with the resume payload, and settles it DISPATCHED, deferred or FAILED under the one retry policy (`MAX_FIRE_ATTEMPTS`, shared with `HookFireService`); it never throws. ADR-0023, ADR-0026.
- **`ContinuationService`** — completion continuations: a target agent fired when a *watched* sub-process reaches a terminal state, carrying its result. **SQLite-backed via `ContinuationRepository`**; dispatch's claim-CAS / fire / sweep / boot-reconciliation model, with a distinct `EXPIRED` state; its registration gates and ADR-0052 snapshot are `ContinuationRegistrationGate`, its resume payload `ContinuationResultReader`, the fire itself `ContinuationFireService` and the start path (validate, dispatch, kill-on-failure) `ContinuationStartService`. ADR-0023.
  - `ContinuationStartService` holds the parent and calls back into its `validate`/`create`/`createJoin` — it is wired with a fully built parent, and the row primitives stay on the repository-facing service rather than being extracted below both classes, which would fork the persistence seam to break a two-class cycle; its gates are `ContinuationRegistrationGate` and its result extraction `ContinuationResultReader`. ADR-0023, ADR-0025.
- **`ContinuationStartService`** — the start path of a continuation: dispatches the run(s) a callback body asks for and registers the continuation watching them, wired with a fully built `ContinuationService` and `DispatchService`; a 4xx never orphans the sub it started. ADR-0023, ADR-0026.
- **`HookFireService`** — the fire of one claimed hook row: re-checks the target and starts it through `DerivedRunStarter` with the `HMR_HOOK_*` metadata, drops a chain over the depth bound, and settles the row; the row writes around the start can throw, so `HookService` isolates every call from the status write. ADR-0107, ADR-0023.
- **`HookService`** — agent-declared status hooks: a target agent fired when a run of the *declaring* agent reaches a status, from every start path. **SQLite-backed via `HookRepository`** (schema v31); the rows are written by `ProcessManager`'s status transitions and handed here after commit, and the fire itself is delegated to the injected `HookFireService`. ADR-0107.
  - **Constraint:** the rows are INSERTed inside the status write's transaction and fired **after** it commits — a fire starts a run, whose own row write must not nest in the triggering transaction (SQLite rule 3). A hook failure is logged and settled on the row; it never reaches the status write. Enforced by `ProcessRepositoryTest#obtainProcessId records the run's CREATED hooks in the same write`, `ProcessHookChainTest#a run reaching CREATED, WORKING and FINISHED fires each status's hook once, in that order` and `HookServiceTest#a fire that throws never reaches the status write and leaves the other rows to fire`.
- **`QuestionsWorkspaceSetup`** — materializes into each workspace at `Process.execute`: the `homer-ask`, `homer-dispatch`, `homer-result`, `homer-join`, `homer-tag` and `homer-inbox` helpers at `{projectRoot}/.homer/bin`, and a `.homer/mcp.json` when `server.mcp.enabled`.
  - **Constraint:** the callback token is read from the env at run time, never written to disk. Enforced by `QuestionsWorkspaceSetupTest#the callback token in the env is never written under the homer directory` and `QuestionsWorkspaceSetupTest#mcp enabled writes a placeholder-only mcp config and points HMR_MCP_CONFIG at it`.
- **`ProcessEventBroadcaster`** — single in-process `MutableSharedFlow` (`DROP_OLDEST`, buffer 128) fanning `ProcessEvent`s out to SSE subscribers; single-node only.
  - **Constraint:** consumers collect via `subscribe()`, not the raw flow: `DROP_OLDEST` makes `tryEmit` always return `true`, so the producer is blind to drops — a sequence id per event lets `subscribe()` spot the gaps. The flow itself is `private`, so a raw collect does not compile. Enforced by `ProcessEventBroadcasterTest#subscribe counts events dropped when a consumer falls behind (audit P2 #22)`.
- **`LangGraphInspectService`** — renders each `Command.LangGraph`'s topology (plus deprecated Mermaid, ADR-0073) via a host-local `homer_langgraph inspect --json` subprocess; read-only, one permit for the whole request. `GET /api/v1/agents/{name}/langgraph`. ADR-0027.
  - **Constraint:** the request budget bounds how long one request holds its permit and is passed as the subprocess timeout, never as a coroutine timeout; a spent budget starts no further command. Enforced by `LangGraphInspectServiceTest#CWE-400 a request whose commands outrun the budget returns within it and releases its permit` and `LangGraphInspectServiceTest#each command is given the smaller of its timeout and the remaining budget`.
- **`LangGraphRunStatusService`** — per-run LangGraph introspection (per-node status + topology, per-sub progress of fan-out nodes from continuations of **any** status) via one `homer_langgraph state` subprocess. `GET /api/v1/processes/{id}/langgraph`. ADR-0044.
  - **Constraint:** `langgraph.json` is read by `readTextBounded` at `MAX_IDENTITY_BYTES`, never through a symlinked artifacts dir; a bad file is no identity (CWE-400, CWE-59). Enforced by `LangGraphRunStatusServiceTest#identity is null for a file over the byte cap and the read stops at the cap` and `LangGraphRunStatusServiceTest#identity is null when the artifacts directory is a symlink, even to a valid identity file`.
  - **Constraint:** a shed `busy` result is **never cached** (it would serve `busy` to all for the TTL). Enforced by `LangGraphRunStatusServiceTest#a shed reading is not cached under its thread, so the next poll of that thread reads the state`.
  - **Constraint:** the "got a permit" flag is set *inside* `withTimeoutOrNull` right after `acquire()` — it can return null with the permit taken, so its return value alone leaks one. Same in `LangGraphInspectService`. ADR-0047 rules 4–5. The boundary race has no test; a shed caller's permit accounting is pinned — Enforced by `LangGraphRunStatusServiceTest#a caller that waits out the queue limit is shed, and the refusal is not cached` and `LangGraphInspectServiceTest#a caller that waits out the queue limit is shed, and the slot comes back`.
  - **Constraint:** the permit is taken **before** the second cache check, so a poll burst for one thread collapses onto runs in flight. Enforced by `LangGraphRunStatusServiceTest#a burst of concurrent polls for one thread collapses onto the runs already in flight`.
  - **Constraint:** the state cache stays a size-bounded LRU (`maxCachedStates`), not a TTL-only map — its key has an agent-writable thread id. Enforced by `LangGraphRunStatusServiceTest#the cache never holds more than its maximum, evicting the least recently read`.
  - **Constraint:** the 4 s cache TTL sits just under the console's 5 s poll; retune together. Enforced by `LangGraphRunStatusServiceTest#the default state cache TTL sits just under the console's poll interval`.
  - **Constraint:** `traversed` is re-filtered against the validated topology (and deduplicated) at use; never pass the runtime's list on. ADR-0075. Enforced by `LangGraphRunStatusServiceTest#status drops a traversed pair that is not an edge of the topology` and `LangGraphRunStatusServiceTest#status collapses duplicate traversed pairs to one`.
- **`Authorizer`** — grants-based authorization: the resolved config compiled into a principal → (isAdmin, grants) map, plus the owner stamped on `ProcessInfo`/`Dispatch`/`Continuation` rows and copied down the chain. ADR-0037, ADR-0038, ADR-0039.
  - **Constraint:** the gate is handler-level and explicit — each route handler calls `hasAction`/`anyGrant`/`readableAgents`/`canSee`/`canControl`/`canRetry`/`canDispatchHop` at its top. No path parsing, no implicit gate; a single-resource denial returns `404`, identical to not-found. Enforced by `RouteAuthorizationMatrixTest#every route answers each denial case with the status its row expects`, `RouteAuthorizationMatrixTest#every registered route has exactly one row and every row names a registered route` and `RouteAuthorizationTest#every secured api v1 handler calls the Authorizer`.

## Status precedence rules

Important invariant enforced by `ProcessExecutor`:

1. Once `ProcessManager` sets a process to `KILLED` (user kill, `KILL_OLD_RUN_CURRENT` lock collision), **no later write** — neither the happy-path `FINISHED` write nor any exception handler — may overwrite it. That includes the run's own start: the `CREATED` write in `ProcessExecutor` and the `WORKING` write in `Process` are CAS from `{CREATED}`, so a kill that lands before them wins (a refused `WORKING` CAS stops the run).
2. The happy path uses `ProcessManager.compareAndSetStatus(processId, {WORKING, CREATED}, FINISHED)`: if the CAS fails because a terminal status landed first, the executor reflects the actual final status in telemetry and logs a warning instead of forcing `FINISHED`.
3. A `CancellationException` after KILLED preserves KILLED and sets telemetry to KILLED. `AgentExecutor`'s `failsTheRun` treats a step's `CancellationException` as a kill only once the run's coroutine is no longer active, and never an output-cap trip. A kill skips the stop phase and `session.markFailed()`; an output-cap trip or a timeout a child raised fails the run. The stored status still follows rules 1 and 5.
4. `AnotherProcessStillActive` (from a `SKIP_CURRENT` lock, or a superseded `KILL_OLD_RUN_CURRENT` replacement), `MaxParallelRunsExceededException` (from `REJECT`) or `UnresolvedLockKeyPlaceholderException` (a `lockStrategy.key` whose `{{NAME}}` the run's env cannot resolve, so unrelated runs would otherwise share one key) → FAILED (never ran).
5. Any other exception → FAILED.
6. **`UNKNOWN`-on-restart**: a process still `CREATED`/`WORKING` at boot is moved to `UNKNOWN` by `StartupReconciliation`. `UNKNOWN` is terminal — in `ProcessRepository`'s terminal set, so such rows are evictable and never block — and distinct from `getProcessStatus` returning `UNKNOWN` for an *absent* id: a reconciled process has a real row with history. Reconciliation stamps its purge times from the agent's current `workspace` (`PurgeSchedule`, defaults if the agent is gone) and `WorkspacePurgeService` sweeps `UNKNOWN` like the other terminal statuses (ADR-0048).

Rule 2's CAS is enforced atomically at the DB level by a `BEGIN IMMEDIATE` transaction, not the old `Mutex`. Telemetry span status must always match the final `ProcessInfo` status — if you touch the happy-path CAS or the exception branches, read the `ProcessExecutorTest` cases first.

## SQLite rules for every change that touches the database

Production runs at `maxProcesses`, up to 150 000 rows — a query that is fast on a test database proves nothing.

1. **Name the index.** Every new or changed query on a table that grows with use (`processes`, `process_inputs`, `process_tags`, `cost_entries`, `questions`, `dispatches`, `continuations`, `result_tokens`) names the index or primary key that serves it, checked with `EXPLAIN QUERY PLAN` on a table seeded to 150 000 rows, with and without `sqlite_stat1` (statistics are gathered at startup and hourly — "Planner statistics" in [`services/persistence/CLAUDE.md`](app/src/main/kotlin/homer/app/services/persistence/CLAUDE.md)). A `SCAN` of such a table is never acceptable on a request, poll, stream, sweep or run-lifecycle path. A new index goes into `Tables.kt` plus a schema-version migration under the same name, its plan pinned in `DatabaseMigrationTest` and one new row in the schema-version table in [`services/persistence/CLAUDE.md`](app/src/main/kotlin/homer/app/services/persistence/CLAUDE.md). The `query-plans` check (ADR-0082) plans every distinct statement production code runs during `:app:test` and reports each full scan of such a table, so a query on one needs a test that runs it.
2. **Know how often it runs.** Before adding a database call, state its trigger and rate: per request, per SSE event and subscriber, per poll tick, per step, per sweep. No query per row inside a loop; batch with `IN`, a join or `batchInsert`. A poll that only needs liveness should check in-memory state such as `ProcessJobRegistry` before it reads the database. The `query-repeats` check (ADR-0082) reports a statement production code runs three or more times in one transaction during `:app:test`.
3. **Keep the write lock short.** A `query { }` block does database work only: no HTTP call, file IO, sleep or large JSON decode inside it, and no coroutine `Mutex` held across it. One logical state change is one write transaction — do not spread one step's bookkeeping over several.
4. **Read only what you use.** On a hot path select the columns you need; never `selectAll()` a row with JSON columns to read its status. Keep large or write-once data out of rows that are updated often: an UPDATE that changes a row's size rewrites the whole row.
5. **Make writes safe to retry.** Exposed re-runs a failed transaction up to `maxAttempts` times, and a commit that throws counts as failed even when the data landed — so a write block must be idempotent, or run single-attempt. The writer handle ([`DatabaseService`](app/src/main/kotlin/homer/app/services/persistence/DatabaseService.kt) `query { }`) is single-attempt by construction, so its write block is not retried and need not be idempotent; the reader handle (`read { }`) keeps Exposed's default, safe because a read block is re-runnable. A `transaction(db.database)` outside `query { }` (e.g. `ServerMetaRepository`, startup-only) still runs on the writer handle and is single-attempt too; only a transaction on some other `Database` carries neither guarantee.
6. **Bound every growing table.** A table that gains rows per run, question or charge gets its retention path in the same change. A sweep selects due rows through an index and takes no write lock when nothing is due.

## Async execution boundary

Most `HomerException`s are thrown inside `ProcessExecutor.coroutineScope.launch { … try/catch … }`, so they **never propagate back to the HTTP handler**: the response for async execution is always `200 {processId}`, failure discovered by polling `/api/v1/status/{id}`. `StatusPages` (installed by `configureStatusPages()`, see [ADR-0002](../docs/adr/0002-unified-error-model-at-http-boundary.md)) therefore only maps exceptions from the synchronous prelude. A new `HomerException` subclass makes the sealed `when` in `homerExceptionStatus` non-exhaustive — the build fails; add the mapping, don't add an `else` branch. A caller's request error goes into the entry handing over to `requestErrorStatus`, mapped there unless it is a `400`; a transfer, capacity or server-side one into the entry handing over to `transferCapacityOrServerStatus`, mapped there unless it is a `500`. Those helpers' `else -> 400` and `else -> 500` are the only intended fallbacks, and the top-level `when` stays exhaustive with no `else`.

## System environment variables

The `HMR_*` variables every command receives are defined in `EnvConstants.kt` and documented for agent authors in [`AGENT.md`](AGENT.md) § Workspace Environment Variables — add a new one to both in the same commit. `HmrEnvVarsDocumentedTest` fails on an `HMR_*` constant `AGENT.md` does not name, unless the test's internal-only list carries it with a reason (`HMR_LG_RECOVER`). Implementation facts that doc does not carry:

- `HMR_PARENT_PROCESS_ID` and `HMR_ROOT_PROCESS_ID` (the flow's first run id) are **removed**, not set empty, at the root run, so an agent `env:` entry or an allowlisted host variable cannot pose as a parent or a flow root (ADR-0058).
- `HMR_AGENT_DIR` is injected last by `AgentScanner`, so no author-set value overrides it; unlike the others it *is* available in workspace path / lock-key templates.

`@SYSENV:VAR_NAME` in `globalEnv`, bearer tokens and agent `env` references a host env var, resolved fail-fast at startup (`SysEnvResolver`), and **declares the value secret**: `secretNamesFor` runs on the *raw* map before resolution and the resulting name set rides on `AppConfig.sysEnvBackedGlobalEnvNames` / `Agent.sysEnvBackedEnvNames` (both `@Transient`, runtime-only) into `WorkspaceConfig.secretEnvNames`, so `SecretRedactor` masks those values in every span. A literal `globalEnv` value is deliberately *not* masked — see SERVER.md's content-egress note. An agent `env` may name only `AppConfig.agentSysEnvNames`, checked by `AgentSysEnvAllowlist` before resolution (ADR-0037); `cron.enabled` rides the same gate, resolved once at agent load into the schedule's on/off state, never into a run env.

That set holds **two kinds of name**, because `resolve` substitutes inside a string rather than replacing the whole value: the map key, and every host variable the value referenced. For `TOKEN: "@SYSENV:REPO_TOKEN"` the key alone is enough — the value *is* the credential; for `HEADER: "Bearer @SYSENV:REPO_TOKEN"` it is not. `SecretRedactor.from` resolves a non-env-key name against the host env (`env[it] ?: hostEnv(it)`), turning the referenced host variable into a needle. Names travel, values are resolved at redact time — don't "simplify" this.

## Logging

Streams, `HOMER_LOG_LEVEL` and `HOMER_LOG_DIR` are documented in [`SERVER.md`](SERVER.md) § Logging. For backend work: the root logger writes to stdout (the console appender) and to the rolling `app.log` file appender in `HOMER_LOG_DIR`; `entrypoint.sh` does not redirect stdout, so in Docker/K8s it is the container log; access lines go to the `homer.access` logger with `additivity=false`, so they land in `api.log` only, and `isNoisyAccessPath` in `configureCallLogging` decides which paths are skipped; `agentdebug` excludes logback from its `:app` dependency to avoid a double SLF4J binding; tests use [`logback-test.xml`](app/src/test/resources/logback-test.xml) (console-only), so they never create `app.log` or `api.log`.

## Adding a new command type

1. Add a subclass of the sealed `Command` class in [`models/Command.kt`](app/src/main/kotlin/homer/app/models/Command.kt) with the appropriate kaml tag (e.g. `@SerialName("myType")`).
2. Implement the executor in `executors/MyCmdExecutor.kt` satisfying the `CommandExecutor` contract, and register it — an `LlmCommand` kind in `LlmCommandExecutors.create` (the LLM guide's recipe, step 3), any other kind in `CommandExecutorFactory`; add a test at `executors/MyCmdExecutorTest.kt`.
3. Update the schema, `AGENT.md` and the rest of the contract surface per root §10 — `SchemaValidationTest` and `AgentMdExamplesTest` backstop the sync.

## Adding a new field to `Agent` or a `Command` subclass

1. Add the field to the relevant model in [`models/Command.kt`](app/src/main/kotlin/homer/app/models/Command.kt) — the LLM commands' option types (`ClaudeCmdOptions`, `CodexCmdOptions`, `LlmRetry`, …) are in `models/LlmCommandOptions.kt`, `Param` in `models/Param.kt` — with the same default it should serialize to (kotlinx.serialization omits defaults unless `encodeDefaults = true`).
2. Update the schema and `AGENT.md` per root §10 — the field table row plus an example using the field.
3. If user-visible, add a [`../CHANGELOG.md`](../CHANGELOG.md) entry (root §8).
4. Add a unit/integration test exercising the new field's behavior.

## Adding a new HTTP endpoint

1. Add the route in the matching per-resource `routes/` file (e.g. `ProcessRoutes.kt` for a secured `/api/v1` process endpoint; a new resource gets its own `Route.xxxRoutes(deps)` file, mounted from `apiV1Routes` in `SecuredRoutes.kt`), in the handleXxx pattern used by existing endpoints.
2. Throw a `ValidationException` (or a sibling such as `QueryParamValidationException`) for validation failures — don't `call.respond(400, ...)` inline; `configureStatusPages` maps it.
3. Call the `Authorizer` explicitly at the top of the handler (no implicit gate) and return `404` rather than `403` for a single-resource denial; a process route parses its id with `processIdParameter` and loads-and-authorizes it with `authorizedProcess`, answering a null one with `respondProcessNotFound()` (a stream route answers its own bodyless `404` and `400`). If the handler can multiply a host resource — a subprocess, an unbounded read, a growing collection — bound it here, and bound the wait it creates. Root §12.
4. Add a `Test` in the route file's `routes/<File>Test.kt` (e.g. `ProcessRoutesTest`; shared mount helpers in `fixtures/`) exercising success + a failure case, **including the denial path** for the gate added in step 3, then document the endpoint in [`README.md`](README.md) (`ApiEndpointDocsTest` fails without its row) and add a [`../CHANGELOG.md`](../CHANGELOG.md) entry (root §8).
5. Add the route's row (credential domain, rule, denial statuses) to `ROUTE_AUTHZ` in `routes/RouteAuthorizationMatrix.kt` (test sources); `RouteAuthorizationMatrixTest` fails on an unlisted route and drives each row's denials. A new MCP tool goes into its tool table there. A denial that diverges goes into `KNOWN_GAPS` only with an open issue ([ADR-0112](../docs/adr/0112-runtime-route-authorization-matrix.md)).
6. Add the route's row to `CANARY_ROUTES` in `routes/RedactionCanaryRoutes.kt` (test sources) — `served`, with the request that reaches its body and the status it answers, or `exempt`, with the one-line reason it carries no run data. `SecretRedactionCanaryTest` fails on an unlisted route, reads every `served` row back as the admin and asserts no secret input value or `@SYSENV`-backed global appears in the body. A new JSON or raw-body response type is covered by adding the row; a new SSE stream also needs its stop marker in the test's `sseStop`, a driver event when it is a broadcast stream, and its entry in the test's exact list of streams — the only cases where the test itself is widened.

## Build commands

```bash
# From repo root, pinning JDK 25 per root §5
export JAVA_HOME=<path to a JDK 25>  # macOS: $(/usr/libexec/java_home -v 25)

app/gradlew -p app :app:test                       # tests only
app/gradlew -p app ktlintFormat :app:test          # pre-commit
# :app:test runs in parallel forks (half the cores); its test-time capture files are per worker
app/gradlew -p app :app:shadowJar                  # fat jar → app/build/libs/homer-<version>-all.jar
app/gradlew -p app :agentdebug:shadowJar           # CLI debugger
app/gradlew -p app :homer-runner:shadowJar         # external runner binary
app/gradlew -p app :runner-protocol:test           # the module :app and :homer-runner share (ADR-0119)
app/gradlew -p app :app:generateThirdPartyNotices  # regenerate NOTICE + THIRD-PARTY-LICENSES.md
app/gradlew -p app --refresh-dependencies --no-configuration-cache --write-verification-metadata pgp,sha256 --export-keys check koverVerify crapReport :app:queryPlanReport detektMain shadowJar dependencyCheckAnalyze :app:pitest  # regenerate gradle/verification-* (ADR-0115) — every task CI runs, the nightly's dependency-check and PIT included
app/gradlew -p app/buildSrc --refresh-dependencies --no-configuration-cache --write-verification-metadata pgp,sha256 --export-keys check  # regenerate buildSrc/gradle/verification-* (separate build)
app/gradlew -p app/buildSrc check                  # buildSrc's own ktlint + tests (not part of `-p app check`)
app/gradlew -p app detektMain -Dorg.gradle.jvmargs="-XX:MaxMetaspaceSize=1g"  # detekt (required in the gate), not in `check`; also fails a file not named after its single top-level class or object (`MatchingDeclarationName`) and caps cognitive complexity (GH #307) and nesting depth (GH #308) per function (thresholds in app/config/detekt/detekt.yml)
app/gradlew -p app :architecture:test              # Konsist architecture rules, required (ADR-0082)
app/gradlew -p app :architecture:architectureReportOnly  # pending (report-only) rules, none at present; never fails
```

`node tools/quality/changed.mjs` runs the quality checks on a change; every other check's report command is in [`../docs/quality-checks.md`](../docs/quality-checks.md).

A Kotlin compiler warning fails the build (`allWarningsAsErrors` in the convention plugin, ADR-0082): opt in or `@Suppress` at the narrowest scope; only `:app`'s tests are opted in to `ExperimentalCoroutinesApi` module-wide.

**Dependency verification (ADR-0115).** Both Gradle builds verify every resolved artifact against the
committed SHA-256 checksums in `gradle/verification-metadata.xml` and, where the metadata records a
`<pgp>` entry for it, against a PGP key trusted by full fingerprint in `<trusted-keys>` and carried in
the committed `gradle/verification-keyring.keys`. Most of the graph is checksum-only today — the keys
of most artifacts are served by no key server Gradle queries, and those entries say so
(`reason="A key couldn't be downloaded"`); fetching such a key by id and regenerating is the fix, not
an exemption. The keyring holds **public keys only** — never a `.gpg`
binary keyring, never private material — it lets a keyless CI or Docker build verify a cold
cache (ADR-0084): those runners reach no key server.

- **A dependency or plugin bump regenerates the metadata in the same commit** (both builds — `buildSrc`
  is verified separately). Regenerate with the § Build commands line, not a shorter one: it names every
  task CI runs, and `dependencyCheckAnalyze` and `:app:pitest` resolve artifacts (`org.owasp`,
  `org.pitest`) that nothing else in the list pulls in — drop them and the regenerated file has no entry
  for them, so the next nightly's dependency-check and PIT runs fail verification. Renovate cannot do it
  for us: hosted Renovate rejects a `postUpgradeTasks` command that is not allow-listed, so a Renovate PR
  is regenerated by hand and the result pushed to its branch. `DependencyVerificationGateTest` fails when
  the version catalog moves ahead of the metadata.
- **A missing key is not fixed by an exemption.** Add the key to the keyring (fetch it from a key server
  by key id, then let the regeneration run trust it) and regenerate. Deleting a `<sha256>`/`<pgp>` entry,
  or adding an `<ignored-key>`, downgrades that artifact — and every artifact the key signs — to a
  checksum check; the gate test rejects an ignored key.
- **Reading a failure.** Gradle prints `Dependency verification failed for configuration <name>` and
  writes `app/app/build/reports/dependency-verification/<run>/dependency-verification-report.html`, which
  names each artifact and why: a checksum that does not match, a key that is not trusted, a key that could
  not be fetched. A checksum mismatch on a version nobody changed is a supply-chain incident — stop and
  investigate, never regenerate over it.
- **Never weaken the mode.** `org.gradle.dependency.verification=lenient|off`,
  `--dependency-verification=lenient|off` and the `GRADLE_DEPENDENCY_VERIFICATION=lenient|off`
  environment variable turn the gate into a log line, and `--write-verification-metadata`
  in a build or workflow trusts whatever that run downloaded. Strict is the default; the gate test fails on
  all four anywhere in `gradle.properties`, the workflows or a Dockerfile.
- **Read the regeneration diff before committing it.** Gradle adds an entry for everything the run
  resolved; an artifact nobody meant to add, or a checksum that changes under an unchanged version, is
  exactly what the gate exists to surface. Gradle only records what the run *downloads*: a warm
  regeneration — where the configuration cache skips project configuration and up-to-date tasks skip
  classpath resolution — records nothing and silently leaves the file incomplete (CI then fails cold
  on artifacts it resolves and the metadata does not list). Regenerate with `--refresh-dependencies`
  and `--no-configuration-cache`, so the run resolves everything CI resolves cold and records the
  trust or checksum each newly seen artifact needs.

Two sibling modules and the module they share: [`agentdebug/`](agentdebug/) is a Clikt CLI running agents locally without the Ktor server via thin stubs ([`agentdebug/README.md`](agentdebug/README.md)) — `:app:test` does not compile it, so build `:agentdebug:shadowJar` after changing an `:app` signature it uses; [`homer-runner/`](homer-runner/) is the reference pull-mode runner instance (ADR-0066), wrapped by [`homer-runner.sh`](homer-runner.sh) with options in [`SERVER.md`](SERVER.md) § *External runners (pull mode)*; and [`runner-protocol/`](runner-protocol/) holds what `:app` and `:homer-runner` share — `:homer-runner` sits on it instead of `:app` — the protocol DTOs, the tar pack/apply code, `UploadWalk`, `DownloadMode`, `PathSafety`, `ProcessGroupSupport` and `Dumpability` (ADR-0119).

- **Constraint:** `:homer-runner` imports no `homer.app` code `:runner-protocol` does not declare, so its jar carries no Ktor server, SQLite, Kubernetes-client or SSH class. Enforced by `RunnerBoundaryTest#the runner imports no homer app code the runner protocol module does not declare`.

## Architecture tests

[`architecture/`](architecture/) is a test-only module: Konsist rules over the `:app`, `agentdebug`, `homer-runner` and `runner-protocol` sources, one `@Test` per rule, each failure listing `VIOLATION <repo path>:<line> <text>`. It runs in `check`, a required check (ADR-0082). Add a rule only for a convention a doc already states, and name that doc here.

A new rule whose code still has findings is tagged `@Tag(REPORT_ONLY)` and is *pending*: `:architecture:test` skips it and `:architecture:architectureReportOnly` (also in `check`) runs it without ever failing, the warn-mode `architecture-backend-pending` check reporting its findings. Promote a rule by deleting its tag once it reports 0, in the commit that fixes its last finding; that commit also removes the check from [`../tools/quality/checks.json`](../tools/quality/checks.json) and its line from the `quality-gate` job, because a lane that writes no report reads as missing. The lane has been empty since the cycle rule became required (ADR-0083 step 3); a rule tagged again brings both back.

| Rule | Source |
| --- | --- |
| Test classes mirror the production package | root §6, "Directory layout" |
| Every service has a `*Test` in its package | root §6, "Layered architecture" (Services row, and the types moved out of it) |
| Every `executors/` `*Executor` has a `*Test` | root §6 |
| Every `homer.app.infra` `*Parser` / `*Validator` / `*Builder` has a `*Test` importing `io.kotest.property` | root §6, "Parsers, validators, formatters and security-relevant input handling" |
| `CommandExecutor`s are `executors/<Name>Executor.kt` | "Adding a new command type" |
| No inline `respond(HttpStatusCode.BadRequest…)` | "Adding a new HTTP endpoint" |
| `Route.*` builders live in `routes/` | "Adding a new HTTP endpoint", "Directory layout" |
| Services, executors, runners, infra, models, config, exceptions don't import `routes`, `auth` or `io.ktor.server` | "Layered architecture" |
| `routes/` doesn't import the run-creation types (`ProcessFactory`, `ProcessExecutor`) — start the run through `AgentRunStarter` | "Layered architecture" |
| `*Response` DTOs live in `models/` (`runners/external/` protocol excepted) | "Directory layout" |
| `:homer-runner` imports no `homer.app` code `:runner-protocol` does not declare | ADR-0119 |
| Declared types use `TelemetryService`, not `OtelTelemetryService` (outside `di/`) | "Key service responsibilities" |
| Tests mock with MockK, not Mockito | root §6 |
| Every handler under `apiV1Routes` makes a denying call — `authorizer.<method>(`, `deniedUnlessAdmin(`, or a `routes/` function every overload of which makes one; a bare `authorizer` argument does not count. A builder mounted under two prefixes is checked under both, an expression-body builder like a block one; a `::fn` handler is checked through `fn` when that name is unambiguous; a route shape the walk cannot read, or a registration-named call on an explicit receiver outside handlers and route-free helpers, is a finding; `GET /heartbeat` and `GET /schemas/agent` are open to any authenticated caller ([`README.md`](README.md)) | root §12 rule 3, "Adding a new HTTP endpoint" |
| A process-info lookup in `routes/` goes through `authorizedProcess`; the two allowlisted sites state why — the services-side `ProcessManager.visibleRootProcessId` was rejected for route lookups; it stays for the root-visibility flags, which answer no denial | root §12 rule 3, "Adding a new HTTP endpoint" |
| Main code reads of run-writable paths go through `FileOperations.readTextBounded` (allowlist with a one-line reason per entry in `RawFileReadRuleTest`) | root §12 rules 2 and 4, ADR-0047 |
| Main code: a source file ≤ `MAX_FILE_LINES`, a top-level class or object ≤ `MAX_CLASS_LINES` (KDoc and annotations excluded), a function body ≤ `MAX_BODY_LINES` (from the line opening it) — one rule each | root §2 |
| Main code: a function (overrides excluded) ≤ `MAX_FUNCTION_PARAMETERS` and a non-`data` constructor ≤ `MAX_CONSTRUCTOR_PARAMETERS`; use a `data` parameter object | root §2 |
| Main code: no pass-through function — a body that is one call forwarding the function's own parameters, unchanged and in order (`{ return x(a, b) }`, `{ x(a, b) }` or `= x(a, b)`, a receiver chain allowed). Exempt: an `override` or `operator` function, a function without parameters, an interface member (a default method included) and a class function named like a member of any interface the class implements (by name over every implemented interface, not only ADR-0083 ports: Konsist does not resolve which member a function overrides; resolving it, or limiting the exemption to the kernel ports, was rejected), a function with a parameter default value (the wrapper supplies something), and a forward whose callee, or any receiver before it, is a non-public (`private`, `protected` or `internal`) member of the same class or object, its companion or a parent class (a constructor property included), or a private top-level function or property of the same file — encapsulation, not a layer (matched by name, receivers unresolved, so another receiver's same-named public member is exempt too). Call the target directly | root §2 ("No abstractions for single-use code") |
| Test files: a test source file ≤ `MAX_TEST_FILE_LINES` | root §2 |
| Comments (length, citations, shortcut words, `todo`, narration, `@Suppress` budget and reason, `remove-in`) | `tools/quality/comment-policy.mjs`, not a Konsist rule; root §9 |
| Backend main code: `jscpd:ignore-start` within `JSCPD_IGNORE_BUDGET`; `@Tag(REPORT_ONLY)` in the architecture tests within `REPORT_ONLY_BUDGET`, which is 0 on purpose: tagging a pending rule raises it in the same commit (the lane's explicit cost) and promoting the rule lowers it again. The console's `jscpd:ignore-start` is budgeted in `console/scripts/size.mjs` (`size-console`) | root §5 "add no new finding", ADR-0082 |
| Each layer imports only itself, the layers below it and the kernel; the kernel only itself | "Layered architecture", "Directory layout" |
| No import cycle between the top-level packages `homer.app.(*)` (the root package is no slice) | "Layered architecture" |

The size caps ratchet (`SizeLimitsTest`): a cap more than 5% of itself (rounded up, at least 1) above the current maximum fails with the value to lower it to; lower the `MAX_*` constant to that printed value. The suppression budgets (`SuppressionBudgetTest`) ratchet the same way: a count above its budget fails, and so does a budget more than the slack above its count — lower it to the printed count, never raise it (the `REPORT_ONLY_BUDGET` rule above is the one exception).

The layering rule reads a file's layer from the diagram row naming a type the file declares or implements (`Process` counts as Execution, after "Status precedence rules"), else from its package: the root package, `routes/`, `auth/` and `di/` are HTTP; `services/` (with `persistence/`) is Services; `infra/` is Infra, the support code the Infra row's own types are; `executors/` is Executors; `runners/queue/` is Execution, the rest of `runners/` Infra; `models/`, `config/`, `exceptions/` and the root-package constant objects (`EnvConstants.kt`, `SpanAttributes.kt`, `HomerHeaders.kt`) are the kernel. Both rules read imports, not fully qualified names in code. The route walk, the lexer it uses and the origin of the size limits are recorded in [ADR-0082](../docs/adr/0082-quality-reports-report-first.md).

## Console DTO contract

`DtoContractTest` (in `:app:test`) writes the serial shape of every DTO the console mirrors in `console/types/homer.ts` to `app/app/build/reports/dto-contract/backend-dtos.json`; the `dto-contract` check compares it with the TS mirror (ADR-0082, [`console/CLAUDE.md`](../console/CLAUDE.md) § Types & backend coupling). The roots are listed in `DtoContract.kt` next to it, and everything reachable from them is exported. A new response DTO the console reads goes into that list, or the check reports its TS mirror as having no backend DTO. A DTO's simple name is its key: two exported classes with one name fail the test.

Every `@Serializable` type the main sources declare that a route in `routes/` responds with is a root, or reachable from one, or listed in `DtoContract.routeBodiesNotMirrored` with the reason the console never reads it — `DtoContractRootsTest` fails on one that is none of the three, and on an exemption that names no class. The scan reads every package, not `models/` alone, so a body another package declares (the external runner's protocol DTOs) is judged too, nested classes included. It reads the route's output from source, on the HTTP path and the SSE one alike: a `respond` argument — a constructor, a call judged by the callee's declared return type, or a name a `val`, a parameter or a lambda parameter binds; an elvis is judged by each operand, a `return` or `throw` operand handing back none — and the `data:` of every `sendEvent` call plus the frame constructors inside every `SseFrame` builder. A `respond` argument or SSE payload the scan cannot read (a hand-built `buildJsonObject` among them) is a finding of its own, so a body never passes unjudged — resolve the form rather than teach it to skip. A new SSE frame payload is a `@Serializable` class in `models/` (`StreamFrames.kt`) and a root of its own: the check then compares it with its TS mirror like any other body.

## Gotchas

- **A test that reads a repo file the test task does not already take as an input — outside `:app`, or inside it but not compiled (a `.md` next to the sources) — must declare it in `guardedRepoFiles`** in `app/app/build.gradle.kts` — otherwise the build cache replays a pass when only that file changes.
- **A new Gradle module needs an empty-dir stub in both Dockerfiles** — `app/Dockerfile` and `app/e2e/Dockerfile` copy only the modules they build, and Gradle refuses an included project whose directory is missing, so `settings.gradle.kts` and their `mkdir -p` lists move together.
- **ContentNegotiation is routing-scoped, not application-level** — installed at the routing root so `/mcp` can override it with `McpJson` (ADR-0018); installing it at application level again throws `DuplicatePluginException` at startup. StatusPages therefore responds on the application-level call where routing-scoped plugins don't apply, so its `ErrorResponse` is serialized explicitly via `apiJson` (`respondText`) — don't "simplify" it back to `call.respond(obj)`.
- **`withTimeout` does not bound blocking IO** — cancellation is only seen at a suspension point, and a thread blocked in a JVM read or write never reaches one, so a stalled peer outlives the deadline. Close the resource the thread is blocked on from a watchdog instead (`SftpTransferDeadline` behind `WorkspaceSync`, ADR-0064; `withTransferTimeout` in `runners/external/TransferWatchdog.kt`, next to the session it bounds). A test of such a deadline must keep the peer stalled until after its assertion.
- **A catch-all in `suspend` code must not swallow cancellation** — wrap the call in `coRunCatching` (`homer.app.infra`, a `runCatching` that rethrows `CancellationException` and lets an `Error` through) by default; otherwise catch `CancellationException` first and rethrow it (or call `ensureActive()` in the catch), and run cleanup that has to finish under `withContext(NonCancellable)`. detekt's `SuspendFunSwallowedCancellation` (ADR-0082) flags a violation; a deliberate exception carries `@Suppress` with a one-line reason.
- **Status precedence** — don't paper over telemetry / process-status mismatches by touching both; find the exception path that is setting them inconsistently.
- **OpenTelemetry** async export — test assertions on exported spans need to force flush the tracer provider.
- **`reloadAgents()` endpoint** — confirm it is still exposed before exposing new UI relying on it (currently used by console `useReloadAgents` mutation).
