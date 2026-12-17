# executors/llm/CLAUDE.md

Dev guide for the LLM harness adapters (`homer.app.executors.llm`).
Project-wide rules live in the root [`CLAUDE.md`](../../../../../../../../../CLAUDE.md) and apply here
too; the cross-cutting backend guide is [`app/CLAUDE.md`](../../../../../../../../CLAUDE.md). This
file is canonical for the LLM harness recipe and its cost accounting
(root §9).

## LLM cost accounting

Every LLM harness attempt (`!<claude>`, `!<codex>`, `!<opencode>`) is cost-accounted regardless of exit
code: `LlmAttemptAccounting` charges what `LlmAttemptPricing` resolves — a lenient stdout scan
(`scanLlmAccounting`) then `LlmCostResolver` (session-spend endpoint → the harness's own cost
figure, or `CostSource.NONE` when the harness reports none and the endpoint doesn't answer).
Success gating (`LlmHarness.inspect`) is strict: exit 0 judges every `result` turn end — one success
and no failed or stopped one, the first non-success deciding the mapping — except an `isErrorExitCode`
stop (a `success`-subtype `result` carrying `is_error` returns `Inspection.Terminal`,
`claude.is_error_stop`), and a non-zero exit is inspected only for its opted-in cap
(`terminalStopConfigured`, Claude's `maxTurnsExitCode`), honouring only `Inspection.Terminal`. See
ADR-0061, ADR-0070.

With `llmPrice.sessionSpend` configured, a finished attempt does not wait for the endpoint:
`LlmAttemptAccounting.finished` returns the harness figure at once, marked `session figure
pending`, and `settle` runs the lookup on the `settlementScope` (the application scope, so the
shutdown drain joins it). The settlement charges the run once and swaps the pending accounting on
the process record through `StepRecords.settleAccounting`; the telemetry hand-off waits for it, so
Langfuse sees the settled figure. The command span is over by then (OpenTelemetry drops attribute
writes after `end()`), so the settled figure and a hand-off failure land on the step's
`llm_cost_settlement` child span, not on the command span — the command span keeps the preview's
`session figure pending`. That waiting hand-off (`LlmTelemetryHandOff.handOff`) is bounded
locally: it holds one of `MAX_CONCURRENT_SETTLEMENT_HANDOFFS` permits while it waits, so concurrent steps
cannot multiply the parsed streams kept alive on the heap, and it waits at most
`SETTLEMENT_HANDOFF_TIMEOUT_MS` for the settlement. A hand-off that finds no permit sheds rather
than queues: it reports the harness figure inline, while the command span is still open, and sets
`telemetry.llm.handoff_shed` on it. One whose settlement outlives the wait bound gives up in the
background — the command span is over by then — reports the harness figure and sets the same
attribute on the `llm_cost_settlement` child span, where the settled figure would have landed. A
shed wait costs the trace's settled figure, never a charge, because the settlement keeps charging
the run on its own scope (CWE-770/CWE-400, ADR-0047 §12 rules 4–5). The permit is released on the
job's completion, never in a `finally` inside it: a scope already cancelled (the shutdown drain)
never runs the body, and eight leaked permits would shed every later hand-off for good. A settlement
that is cancelled or whose lookup blows up still charges the harness figure; any other failure leaves
the attempt on its pending figure, logged. Without the endpoint, and on every abort path (timeout,
output cap, run cancelled), accounting stays inline and uncancellable as before. See ADR-0089.

A stop-interrupted attempt (the step's own timeout with `onTimeout: stop`, or the run's soft
deadline; ADR-0108) is accounted like any abort, with two differences: a CLI `result` event the
SIGINT interrupted output still produced is parsed and charged normally, and one that never arrived
is charged through `accountAborted` — either way the interrupted step carries the spend. The
attempt is never retried or escalated. The session id the harness parsed from that output is
surfaced to the run's `onStop:` steps as `HMR_STOP_SESSION_ID`, gated by `StopContext` (dropped
unless it matches `[A-Za-z0-9-]{1,128}`) before it reaches any environment.

The executor captures the attempt's own wall-clock window (Homer server time, immediately
before and after the shell call) and hands it to `resolve`. With the endpoint's request-window
keys configured (`requestsPath` / `startedPath` / `requestSpendPath`), the resolver prices the
attempt from the spend rows whose start falls inside that window, and the window's row count —
not the session-wide `callsPath` — is the ingested figure for the completeness poll. This is
what makes a `--continue`-resumed session (one `session_id`, several runs) charge each run only
its own requests. Without the keys the resolver is unchanged. See ADR-0061.

An attempt can end more than one turn (Claude writes a second `result` when a background
subagent finishes after the first). A harness reports `TurnEnd.costUsd` **cumulatively** for
its process and `usage` per turn, so the scan charges the highest cost reported and sums the
usage, and `LlmTelemetryService` splits the attempt's cost across its generations. An adapter
whose CLI reports a per-turn cost must accumulate it before emitting, in the per-read state its
`translator()` returns (ADR-0070, as amended): each read of one attempt's stdout starts from zero,
so no figure crosses into another read or run. A charged attempt is
never left without a priced generation: with no successful turn end its last turn end carries
the charge, and with no turn end at all one fallback generation does. See ADR-0074.

Only an exit-0 stream is parsed strictly. The telemetry hand-off and cap inspection of a non-zero
exit, and an attempt whose shell threw or whose accounting was cancelled (where `execute`'s own
hand-off never runs), read the stream with `parseNdjsonLenient`, so a killed CLI's truncated last
line costs that line only. Each skipped line counts into `telemetry.llm.malformed_events`. The
read is bounded at 32 MiB and the parse at 50 000 events kept; a tripped bound sets
`telemetry.llm.handoff_truncated`, a shed at the concurrency or wait bound
`telemetry.llm.handoff_shed` (ADR-0047 §12 rule 4); the abort-path hand-off runs under a 5 s
timeout. The cost scan's read is bounded too (fixed, not `maxOutputBytes`): it skips a line over
4 MiB, stops after 32 MiB, and either sets `llm.cost.scan_truncated`.

## Escalation tiers

`escalate` (ADR-0079) is executor-owned: `LlmHarnessExecutor` runs tier 0, judges each next tier's
`when` through `TierEscalation` with `HMR_LLM_OUTCOME` / `HMR_LLM_EXIT_CODE`, and reruns the same
compiled prompt on `LlmHarness.escalated(command, tier)`. Tiers continue the attempt numbering, and each tier's
attempts are accounted like any other and reported, except a `malformed` tier the next tier takes
over: that tier is accounted only, since it hands the step to the next model. An empty `escalate`
must stay a single pass with no predicate evaluated — `LlmHarnessExecutorTest` pins it.

## Adding an LLM harness

A new LLM coding CLI is a small `Command` subclass (the `LlmCommand`
contract) plus an `LlmHarness` adapter, not a new executor —
`LlmHarnessExecutor` (retry; `LlmAttemptRecording` owns the attempt's output
shaping, pricing, accounting and telemetry hand-off) is shared. See
ADR-0070. `LlmAttemptRecording` deliberately stays the facade that builds
`LlmAttemptOutput`, `LlmAttemptAccounting` and `LlmTelemetryHandOff` with
their shared harness-named logger in one place — the executor holds none of
the three directly, and unpacking them into it was the rejected alternative.
An adapter is stateless: the only state it may keep lives in the
translation `translator()` returns for one read (see "LLM cost accounting" above).

0. Add the `Command` subclass implementing `Command.LlmCommand`, with its
   `@SerialName`, its `homer-agent.schema.json` `Command.oneOf` entry and its
   AGENT.md section, as in [Adding a new command type](../../../../../../../../CLAUDE.md#adding-a-new-command-type)
   and root §10.
1. Implement `LlmHarness<C>` in `executors/llm/MyHarness.kt` (`id` — the command's
   kind, which keys the `LlmEventStreamService` map and names the `llm/<id>/` fixture
   directory; argv, translator, inspect, escalated; `translatorKeepsState` true if a translator carries
   state across lines; `reportsCost` false if the CLI has no notion of its own USD cost;
   `countsModelCalls` false unless each message id is one model request).
2. Add a captured-stream fixture under
   `src/test/resources/llm/<id>/` and a `MyHarnessTest`.
3. Register it in `LlmCommandExecutors.create` (`LlmHarnessExecutor(MyHarness(), …)`).
4. Register the adapter in the harness map passed to `LlmEventStreamService`
   in `di/ServicesWiring.kt`, so `/llm-events` serves the new kind.
5. Add the kind to the console's `LLM_KINDS`.
