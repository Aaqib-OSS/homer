---
status: accepted
date: 2026-09-27
deciders: Lukáš Vlk
amended: 2026-10-09, 2026-10-31, 2026-11-12, 2026-11-19, 2026-11-20, 2026-11-21, 2026-11-24, 2026-12-03, 2026-12-04
---
# ADR-0070: LLM harness adapter boundary and canonical event model

## Context and Problem Statement

Homer runs two LLM coding-harness CLIs as subprocesses, Claude Code
(`!<claude>`) and OpenAI Codex (`!<codex>`), and wants to add more. Today the
two executors share only a lenient NDJSON reader and a copy-pasted retry
loop; every observability feature — Langfuse generation/tool spans,
per-attempt cost accounting, the session-spend resolver, usage on the
process record, the console's structured conversation view — is
Claude-specific code that Codex does not have. A third harness would copy
the ~200-line loop a third time and still start with none of it.

## Decision Drivers

- Adding a harness must cost one adapter, not a copy of the executor loop.
- Claude's spans, cost accounting, and fallback-reason vocabulary must not
  change for existing operators and dashboards.
- The console must render conversations without knowing any CLI's dialect.
- §12 bounds (session-id gating, call-count caps, redaction) must live in
  one place, enforced for every harness, not re-implemented per adapter.
- The session-spend resolver (ADR-0061) must serve every harness, not just
  Claude.

## Considered Options

- (A) One generic `LlmHarnessExecutor` plus a small stateless per-harness
  adapter (`LlmHarness`) that only knows argv-building and line translation.
- (B) An abstract base executor with template methods each harness overrides.
- (C) Shared services only (a common accounting/telemetry library), each
  harness keeping its own executor and retry loop.

## Decision Outcome

Chosen option: **"(A) generic executor + adapter"**, because it is the only
option that puts the retry loop, accounting, telemetry, and streaming in
exactly one place while keeping each harness's CLI-specific knowledge
(argv shape, its own JSONL dialect, its own success/failure rules) fully
isolated and independently testable. Option B still lets state leak into
"template" hooks and does not stop the loop itself from drifting between
subclasses; option C leaves a third executor free to skip a bound the
shared services never enforced directly.

The adapter contract lives in `homer.app.executors.llm.LlmHarness.kt`:

```kotlin
interface LlmHarness<C> where C : Command, C : Command.LlmCommand {
    val id: String
    val reportsCost: Boolean
    fun argv(command: C, env: Map<String, String>): List<String>
    fun processEnv(command: C): Map<String, String> = emptyMap()
    fun stdOutFilter(command: C): LlmStdOutFilter? = null
    fun translate(line: JsonObject): Translation
    fun inspect(events: List<LlmEvent>, raw: List<JsonObject>, command: C): Inspection
}
```

> **Amendment (2026-10-09) —** The interface also declares `val countsModelCalls: Boolean`, described below, and `fun escalated(command: C, tier: LlmEscalation): C`, added by [ADR-0079](0079-llm-steps-escalate-to-another-model-on-a-bad-outcome.md).

> **Amendment (2026-10-31) —** An adapter may carry **bounded per-instance accounting state**. ADR-0074 requires a harness whose CLI prices a run per step to emit a cumulative `TurnEnd.costUsd`, and the canonical model has no place to keep a running total — so `OpencodeHarness` holds a `StepCostTotals` keyed by the CLI's session id: a step counts once by the id the CLI puts on it, and the retained state is bounded by session and step count, shedding one eldest bucket. "No shared mutable state" below reads as no *shared* state: the totals are the adapter's own, per instance — the executor factory, the `/llm-events` harness map and agentdebug each build their own adapter — and the step-id dedupe makes `translate` idempotent per instance rather than order-dependent.

> **Amendment (2026-11-12) —** The interface also declares `fun terminalStopConfigured(command: C): Boolean = false`, and `inspect`'s contract widens with it. Claude Code does not always exit `0` at `maxTurns`, so a harness whose command opted into a terminal stop is consulted on a non-zero exit too: `LlmAttemptOutput.nonZeroOutcome` reads that attempt's stdout leniently and bounded, and honours **only** `Inspection.Terminal`, rewriting the exit code exactly as the exit-0 path does. Every other verdict — and a stream that cannot be read at all — leaves the exit's own failure as it was, so no non-zero exit turns into a malformed one. A harness that never returns `Terminal` keeps the `false` default and its non-zero behaviour unchanged. The member is a deliberate widening of the adapter contract rather than an implicit rule: the alternative — no new member, reading every non-zero exit's stdout leniently and honouring only a `Terminal` verdict — would spend an extra bounded read on the failed attempt of every harness, opted in or not.

> **Amendment (2026-11-19) —** Supersedes the 2026-10-31 amendment. Adapters hold no state. `translate` becomes `fun translator(): (JsonObject) -> Translation`, a fresh translation for one read of one attempt's stdout, and per-read state lives only there: `OpencodeHarness` keeps one running total per read, with no session buckets, step-id dedupe or caps. No cost state outlives a read or crosses into another run, while `TurnEnd.costUsd` stays cumulative per process ([ADR-0074](0074-cost-of-an-attempt-that-ends-more-than-one-turn.md)): the running total is the whole process's cost, summed over every session that stdout carries (a subagent's included), where the per-session buckets charged only the largest. One translator serves one sequential traversal. Each reader — the accounting scan, the telemetry hand-off, each `/llm-events` tail — asks for its own translator. A tail resumed from a cursor of a harness whose translator keeps state (`val translatorKeepsState`, true for opencode) first translates the lines before the cursor, emitting none of them, so its cumulative figure counts them; any other harness's tail seeks straight to the cursor.

> **Amendment (2026-11-20) —** A `success`-subtype result carrying `is_error` may map to an opt-in `Inspection.Terminal` too. Claude's options gain `isErrorExitCode`: when it is set and the raw `result` line is that pair, `ClaudeHarness.inspect` returns `Terminal(isErrorExitCode, "claude.is_error_stop")` instead of `Malformed`, so the step ends with that exit code, is never retried, and `continueIfFail` applies — the same shape `maxTurnsExitCode` gives an `error_max_turns` stop. Unset (the default) keeps the fail-closed `Malformed` verdict, and no other subtype, and no stream without a `result` line, maps. `terminalStopConfigured` keeps its meaning unchanged — it gates non-zero-exit inspection on `maxTurnsExitCode` alone, because an `is_error` result arrives at exit 0: the mapping rides the exit-0 `inspect` path, and a non-zero exit keeps the verdict its own exit code gives it. `Inspection.Terminal` now carries the span attribute the stop sets, so a trace tells which opt-in produced it; `claude.is_error_stop` keeps its `claude.*` name for the same reason as `claude.max_turns_stop` above.

> **Amendment (2026-11-24) —** The exit-0 verdict judges **every** turn end of the stream, not its first. Claude can write a second `result` when a background subagent finishes after the main turn, and an earlier success must not hide a later failed or stopped one (CWE-754/CWE-636). Success requires at least one success turn end and no non-success one; the first non-success end decides the mapping — a `Stopped` end to the `maxTurnsExitCode` terminal (or `Malformed` when unset), a `Failed` end to the `isErrorExitCode` terminal (or `Malformed`). The 2026-11-20 amendment's "the raw `result` line" reads as the failing turn end's own line, the one at that end's ordinal among the stream's turn ends; a missing line leaves the failure malformed. A `result` line the typed decode rejects keeps its raw line but yields no turn end, so on the exit-0 path a mismatch between the raw `result`-line count and the turn-end count fails the verdict closed (the non-zero path stays as the 2026-11-12 amendment made it: lenient, honouring only `Terminal`). Claude still does not share `inspectTurns`: that helper ignores a `Stopped` turn end, which Codex and opencode rely on, while Claude treats a stop as a failure and maps it to a terminal of its own — the alternative of extending the helper with the terminal mappings would put Claude's verdict shape on every harness for no behaviour any of them wants.

`id` equals the command's `kind` (`claude`, `codex`, …), and `reportsCost`
states — once, per adapter, with no default — whether the CLI itself prices
a run. The translation `translator()` returns is total (never throws) and
yields a `Translation` (`Events`, `Ignored`, or `Malformed(reason)`); `inspect` judges an attempt
and returns `Success`, `Malformed(reason)`, or
`Terminal(exitCode)` for a recoverable stop the agent opted into
(Claude's `error_max_turns`). The executor consults it on exit 0, and — when
the adapter answers `terminalStopConfigured(command)` with true — on a
non-zero exit as well, where only `Terminal` is honoured: every other verdict
leaves the exit's own failure untouched. Adapters are constructed with their own
config only — no shared mutable state — so each is tested as plain
functions against recorded stdout lines, independent of the executor.

`homer.app.models.LlmEvent` (added in Task 1) is the six-kind canonical
model every consumer reads: `SessionStart`, `AssistantMessage`, `ToolCall`,
`ToolResult`, `TurnEnd`, `TransientError`. Six, deliberately — thinking
blocks, Claude `system` subtypes other than `init`, Codex `turn.started` /
`item.started` / `item.updated`, and any other line Homer does not act on
all translate to `Ignored`. They carry no decision Homer makes and adding a
seventh event per harness quirk would re-couple every consumer to that
quirk; the adapter boundary, not the event model, is where a CLI's
peculiarities are supposed to stay. `Command.Claude` and `Command.Codex`
both implement the new marker interface `Command.LlmCommand` (`cmd`,
`prompt`, `retry`, `label`, `timeout`) so the generic executor reads either
uniformly; `ClaudeRetry` is renamed `LlmRetry` (fields and the schema
`$defs` entry unchanged — no serialized shape changes, so no schema or
AGENT.md field-table edit follows).

**Cost-source rule.** `CostSource.NONE` (wire `none`) applies only to a
harness whose CLI reports no cost (`reportsCost = false`) when no
session-spend endpoint answered; a Claude attempt without a cost figure
keeps today's `cli` source and fallback reasons. `reportsCost` is what lets
the executor tell "this harness never prices runs" apart from "Claude
priced this run at zero because a fallback path failed" — collapsing the
two into one `null` check would silently mis-tag a degraded Claude figure
as an unpriced one.

**Call counting is per adapter.** The session-spend re-poll (ADR-0061)
waits until the endpoint has ingested as many calls as the attempt made,
counted as distinct message ids. That holds only where a message id is one
model request, so each adapter states it in `countsModelCalls`, again with
no default. Claude's `message.id` is one API response (`true`). Codex item
ids are not (`false`): one response can carry a message and a tool call, so
an item count over-states the calls, and every Codex run with a tool call
waited out the whole 30 s schedule and was marked `incomplete` although the
figure was complete. A harness that cannot count passes no expected count,
and the resolver instead accepts a figure once two successive readings
agree on both calls and cost and show at least one call; a figure still
moving when the schedule ends is charged and marked `incomplete: figure not
stable across polls`. The trade: an endpoint that stalls for a whole poll
gap mid-ingestion is accepted as an unmarked under-count, where the item
count never accepted early. Refused: counting agent messages only, which
under-counts a response that is only a tool call and so ends polling early
by construction. Gained besides the latency: the Codex expected count no
longer comes from agent-written stdout at all. This narrows ADR-0061's
promise that an under-count is always visible: it holds only for a harness
that counts model calls. That includes its 1 000-call cap mark, which is
not applied to Codex. That mark flags calls beyond a capped count that the
endpoint never confirmed, and a Codex attempt has no count to cap. Marking
Codex sessions above 1 000 items would key on a number that over-states
requests, and would leave the same stall trade in place for every smaller
session.

**Version pin stays outside the canonical model.** `ClaudeHarness.inspect`
reads `claude_code_version` off the raw `system` line in the `raw:
List<JsonObject>` parameter (the strict-parsed line list the executor
already holds) to enforce `requireClaudeCodeVersion`, exactly as today. This
keeps a Claude-only field out of `LlmEvent.SessionStart` rather than adding
`cliVersion: String?` that no other harness would ever fill.

**The broadcast stream is replaced.** `GET /api/v1/stream/processes/{id}`
(`claude.event` frames, in-process fan-out via `ProcessEventBroadcaster`)
is removed in favor of `GET /api/v1/stream/processes/{id}/llm-events`, a
per-subscriber SSE stream modelled on `LogTailService`'s file-follow: it
serves canonical events from byte 0 with `Last-Event-ID` resume (the
frame id is `cmdIndex:attemptIndex:lineOffset:eventIndex`, because one
stdout line can translate into several events), in
per-command mode (`?cmd=N`) or process mode (follows the process's LLM
harness commands in order, each retry attempt after the previous one), and
closes with `llm.end` once the process is terminal (per-command mode also
once a later command starts). The broadcast's one known consumer, a Slack connector
(subscribes with `progress.claudeEvents: true`, reads `assistant` /
`tool_use` blocks to live-edit a Slack message), treats a `404` as
"endpoint unavailable — step-level progress only" and so degrades rather
than breaks; it still needs one coordinated release to move to
`/llm-events`.

`ExecutionInfo`/`ExecutionInfoResponse` gain `kind: String` — the command's
serial name — persisted in the existing `executions` JSON column (no new
SQLite column, no migration); it defaults to `""` for rows predating the
field.

### Consequences

- Good: one retry/accounting/telemetry loop instead of N; a redaction path
  that only has to be correct once; Codex reaches feature parity with
  Claude (spans, usage, session-spend pricing) for free; the console
  becomes harness-agnostic, gated on `kind` rather than sniffing content.
- Good: adding a harness after this lands is its `Command` subclass (with
  the schema entry and AGENT.md section any command type needs), one adapter
  file, one fixture directory, one adapter test, and three registrations:
  `CommandExecutorFactory`, the `/llm-events` harness map and the console's
  `LLM_KINDS`. Nothing in accounting, telemetry, streaming or the console's
  rendering changes.
- Bad: the `llm.*` span attribute renames (`claude.session_id` →
  `llm.session_id`, etc.) break existing Langfuse filters/dashboards built
  against the old `claude.*` names — a breaking change called out in the
  changelog.
- Bad: the Slack connector needs a coordinated release to consume
  `/llm-events` instead of the removed broadcast stream.
- Bad: until a recorded Codex stream replaces them, the Codex adapter
  fixtures are hand-written from the documented CLI schema rather than
  captured from a real run — the same authoring risk ADR-0057 already
  accepts for modelled-but-unread Claude fields, now extended to a second
  harness.

- Neutral: `LlmEventStreamService` repeats `LogTailService`'s follow skeleton
  (poll, containment guard, final drain at a terminal status) instead of sharing
  it. The two are kept separate on purpose: `/logs` ships raw byte chunks addressed
  by one offset, while `/llm-events` must split lines on bytes, bound a held line,
  translate through an adapter, address events by `lineOffset:eventIndex`, and
  re-target retry attempts and later commands. A shared core would have to carry
  all of that as options for one of its two callers. The terminal-status sets are
  the one piece that must agree; `LogTailService`'s set points at the other.
- Neutral: the span attributes `claude.dropped_system_events` and
  `claude.max_turns_stop` keep their `claude.*` names because both are
  Claude-only features: the drop filter comes from
  `server.claudeDropSystemSubtypes` via `ClaudeHarness.stdOutFilter`, the
  terminal stop from `ClaudeHarness.inspect` on `maxTurnsExitCode`. A neutral
  name comes when a second harness grows either.
- Neutral: the config key `server.claudeStreamPollMs` keeps its name although it
  now paces the harness-neutral `/llm-events` poll. Renaming it would add a second
  breaking config change to this one for no behavior change; a rename with a
  deprecated alias can come with the next config-breaking release.

## Pros and Cons of the Options

### Option A — generic executor + adapter

- Good: the loop, the bounds, and every consumer live in exactly one place.
- Good: adapters are pure functions over recorded fixtures — no executor
  scaffolding needed to test a new CLI's translation.
- Neutral: the adapter interface is a contract every future harness must
  satisfy exactly, including harnesses whose event shape doesn't map
  cleanly onto the six kinds.
- Bad: the six-event model is a real constraint — a harness with a
  genuinely new concept still has to fit it or ADR-0070 gets revisited.

### Option B — abstract base executor with template methods

- Good: less new interface surface than a from-scratch adapter contract.
- Neutral: still lets each subclass keep some of its own state.
- Bad: nothing stops a "template method" override from reimplementing a
  piece of the loop (retry timing, accounting) slightly differently per
  harness, which is the exact drift this ADR exists to end.

### Option C — shared services only

- Good: least structural change; each executor keeps calling into common
  helpers.
- Neutral: each harness still owns its own retry loop and wiring.
- Bad: a bound implemented as a shared *service* is opt-in per caller; a
  third executor can simply not call it. The generic-executor option makes
  the bound structurally impossible to skip.

## Security (§12)

| Bound | Where it lives now | Denial test |
| --- | --- | --- |
| Session id charset / length | `LlmEvent.SessionStart` construction (`gateSessionId`) | adapter test: bad id → `null`; executor test: `null` id → resolver skipped, reason `no session id in output` |
| Model-call count ≤ 10 000 | generic accounting scan | executor test with 10 001 distinct message ids |
| Polling expected-calls ≤ 1 000 | generic executor | existing ADR-0061 test, moved |
| No call count: never accept a single reading, a zero-call reading, or two readings that differ | `LlmCostResolver` stable-figure rule | resolver tests: one repeated reading → 2 requests; repeated `calls: 0` → whole schedule, marked; same calls at a different cost → not settled |
| Stdout read chunk ≤ 1 MiB; held line ≤ 4 MiB per subscriber, a longer line dropped whole | `/llm-events` stream; the `/logs` tail reads ≤ 1 MiB per `log.chunk` too, cut on a whole UTF-8 character | stream tests with a 3 MiB unterminated line and a > 4 MiB line followed by a valid one; tail tests with a 3 MiB file and a character across the 1 MiB boundary |
| Redaction before egress | executor (span attrs), telemetry (all attrs), `/llm-events` (each translated event, re-encoded; one the mask breaks is dropped, logged once per stream). The raw line is not the unit: a secret written as `\uXXXX` escapes is cleartext only after parsing (CWE-200) | one test per sink with a declared secret in prompt, tool input, tool output, result text; stream test with an escaped secret in message text and tool input and output |
| `/llm-events` visibility | `canSee` in the handler, `404` otherwise; `404` for a `cmd` that is not an LLM harness command | route test: other principal → 404; `cmd` pointing at a `!<script>` → 404 |
| `/llm-events` process mode follows only this process's own artifacts | tracked path must resolve directly inside the process's artifacts dir (the `/logs` containment guard, reused) | stream test with a tracked path outside the dir → ignored |
| Stdout artifact containment at open (CWE-22, CWE-59): a symlink (dangling or not), hard link, FIFO or other non-regular file at the artifact name is never served | resolve: `PathSafety.assertContained` + `assertNoSymlinkComponentsBelow` → `404`; every open: `PathSafety.isLinkedOrSpecial` refuses, then `FileChannel.open` with `NOFOLLOW_LINKS`; a refused file is warned about once and yields nothing. Same guards in `/logs` (`LogTailService`) and `/artifacts` (`ArtifactService.resolveArtifactPath` at resolve, `LocalFileOperations.streamFile` again at open, immediately before `openBounded`). A FIFO swapped in between the check and the open still blocks that one subscriber's open; for a hard link the same race applies at `/artifacts`' open, since `O_NOFOLLOW` does not catch nlink: same-UID residual, ADR-0047. Whole-file reads that only feed this run's own `output.value` span (`LocalFileOperations.readText` in the command executors) keep no link check: the agent already runs as Homer's UID and can copy any file it can read into its own stdout without a link, so the check grants no principal anything, while refusing there would fail the command after it ran; Langfuse viewers already see every run's spans | stream and tail tests: symlink outside the dir, symlink to a sibling artifact, dangling symlink, hard link, FIFO, symlink planted after resolve → nothing served; a regular file still streams |
| SSE slots per caller | `withSseSlot`, unchanged | existing test extended to the new route |
| Cost charged exactly once per attempt under cancellation | generic executor, moved verbatim | existing ADR-0061 tests, run against the generic executor |

> **Amendment (2026-11-21) —** The row's opens no longer check the path: `/artifacts` (`LocalFileOperations.streamFile`), `/logs` (`LogTailService`) and `/llm-events` (`LlmEventStreamService`) open the file `O_NOFOLLOW | O_NONBLOCK` and refuse it unless `fstat` on the opened descriptor reports a single-link regular file ([ADR-0047](0047-security-by-design-and-threat-model.md), amendment 2026-11-21); the streams then follow that descriptor alone. The row's hard-link race is closed, and a FIFO swapped in is refused at once instead of blocking the subscriber's open.

`/llm-events` redaction uses the run's in-memory `SecretRedactor` and, after
a restart, one rebuilt from the process's stored secret-input keys
(`processes.secret_input_keys`, ADR-0052) — the same exposure level as the
raw `/artifacts` endpoint, which has never redacted. So after a restart
only `secret: true` input values are masked in `/llm-events`; `@SYSENV:`-backed
values and the callback token are masked only while the run's redactor is in
memory, and the raw `/logs` tail and artifacts are never masked. Removing the broadcast
stream also removes a fan-out path where one producer's events reached
every subscriber of a process through a shared, bounded buffer
(`ProcessEventBroadcaster`); `/llm-events` is per-subscriber instead. Nothing
new is written where another principal can write: `kind` and `usage` are
server-derived from the canonical event stream, never agent-derived.

**Accepted residual: a cancelled attempt can go unpriced.** A genuinely
cancelled attempt skips the remote spend lookup, ADR-0061's availability
trade that keeps a cancelled run from holding its `NonCancellable`
accounting block open. It then charges only the CLI figure. A Codex attempt
has none, so it charges nothing, and neither does a Claude attempt cancelled
before its `result` event, which already held on main. A caller allowed to
cancel a run can therefore end it unpriced and outside `costLimits`. Closing
this needs a lookup that outlives the cancelled attempt without holding its
block: a bounded background reconcile, with its own queue bound per §12
rule 5. That is structural work of its own and a follow-up to this ADR, not
part of it.

## Amendment (2026-11-20): The console bounds and render-guards the event buffer

The console tails `/llm-events` frames whose `event` is only cast to the canonical event type, so the
frame is attacker-influenced input (ADR-0047 rule 2).

- **Bounded memory (CWE-400).** The buffer holds at most `MAX_LLM_EVENTS` events and
  `MAX_LLM_BUFFER_CHARS` characters, dropping the oldest; one event is at most `MAX_LLM_EVENT_CHARS`.
  The size is measured by walking the event in place, never by serializing it, so a multi-MiB payload
  is not copied just to be discarded, whether it sits in the payload field, in an undeclared extra
  field of a known kind, or in an unknown kind. A payload field past the cap is replaced by a note; an
  event still past it (an identity scalar, or JSON overhead) becomes a `transient_error` note. The walk
  has a depth limit and reports a deeper value as oversized. Every arm that pushes into the buffer,
  the malformed-event note included, runs the same eviction caps.
- **Render safety (CWE-20).** A missing or null `event`, or one whose fields the renderer reads without
  a guard (`turn_end` status and usage, `assistant_message` text), degrades to the `transient_error`
  note: an unguarded throw there reaches the `(dashboard)` route error boundary, which replaces the whole
  conversation page with its error card, and "Try again" would replay the same frame forever.
- **Flushing.** Frames accumulate in a plain array and publish to React state at most once per
  animation frame, so a flood costs one state copy per frame, not one per event.

## Amendment (2026-12-03): Homer injects the starting prompt as a seventh event kind

The CLIs receive the command's compiled prompt on stdin and never echo it, so the canonical stream
carried no trace of what the run was asked to do — the console's conversation view began at the
first assistant message. `LlmEvent` gains `Prompt(text)`, and the "six, deliberately" rule above
reads as the rule for **translators**: the six translated kinds are still the whole dialect surface,
and no harness adapter produces `Prompt`. It is injected by Homer, so it re-couples no consumer to a
CLI quirk.

- **Injection point.** `LlmHarnessExecutor` records the compiled prompt on the attempt's artifact
  paths and `LlmEventStreamService` emits it once per attempt, before the first stdout line, on a
  fresh subscription to that attempt. It is in-memory only: a tail that resumes from a persisted
  artifact after a restart emits no prompt, exactly like the other secret-input values ADR-0052
  leaves unmasked there. Persisting the prompt pre-redacted — masked once with the run's redactor
  at recording time, so it would survive a restart — was considered and rejected: it would add a
  second persisted secret-bearing column whose mask is frozen at recording time, while keeping the
  redaction uniformly at the stream edge means every event, prompt included, is masked by
  whatever redactor serves the stream. The accepted residual is that a restart costs the
  Conversation view its first block for finished runs, while every other event replays.
- **Cursor.** The frame's id is `cmd:attempt:0:-1` — `lineOffset 0` because it precedes the file's
  first line, and the sentinel `eventIndex -1` because no line produced it. `StreamCursor.parse`
  accepts a negative `eventIndex` only as that pair, so a forged `cmd:attempt:5:-1` still fails
  closed; the console's dedupe cursor needs no change, since `0:0:0:-1` precedes `0:0:0:0` and a
  replayed prompt frame is dropped as any other replay.
- **Redaction (ADR-0047 rule 2).** The prompt is a secret-bearing string, so the emitted event goes
  through the same `SecretRedactor` and mask-drop path as every decoded line: a prompt whose masking
  breaks is dropped with the one-line `logMaskDrop` warning and no body. A prompt past
  `MAX_LINE_BYTES` is replaced by `[prompt of <n> bytes omitted]` rather than truncated or streamed
  whole (CWE-400).
- **Telemetry.** `LlmTelemetryService` ignores the kind: the prompt already reaches Langfuse as
  `langfuse.observation.input` on the generation span, and a second attribute would duplicate it.

## Amendment (2026-12-04): The console bounds the raw log tail and the artifact view

The console holds two more views of attacker-controlled output that the event buffer's bounds did not
cover: the raw `log.chunk` tail and the artifact body behind the output tabs (ADR-0047 rules 2 and 4).

- **Raw log tail (CWE-400).** `useProcessLogStream` keeps at most `MAX_LOG_BUFFER_CHARS` characters, one
  chunk at most `MAX_LOG_CHUNK_CHARS`, dropping the oldest past the cap at a line boundary — or, when the
  only boundary is the content's end, at a whole character — and sets a `truncated` flag the view renders
  as a "truncated — download for the full output" note. The `offset` still counts every byte, so the
  `Last-Event-ID` resume contract is unchanged. Chunks accumulate and publish to React state once per
  animation frame, re-tailing the buffer per frame rather than per event; a push that would overflow the
  buffer folds and publishes synchronously instead, so the cap holds even where no frame runs (hidden
  tab), at the cost of several publishes per frame while a stream floods.
- **Artifact view (CWE-400).** `fetchArtifactContent` reads at most `MAX_ARTIFACT_VIEW_BYTES` of the body
  incrementally, cancels the reader at the cap, and aborts past `ARTIFACT_VIEW_TIMEOUT_MS` with an error
  that states the limit only. The JSON tree parses at most `MAX_TREE_VIEW_CHARS` of what the raw view
  shows, falling back to plain text when the capped slice parses to nothing.
- **The download stays unbounded** — the cap is a rendering bound, not a data one: `downloadArtifact`
  streams the whole file to a blob and never passes through the view cap or the tree.
- **Fixed, not configured.** The caps are exported constants beside the event buffer's, mirroring its
  mechanism and comment style (CWE-400). Config-tunable caps were considered and rejected: every open tab
  would have to fetch and re-validate the values before the first frame renders, a flooding run could
  outgrow any default while that fetch was in flight, and no operator request to trade tab memory for
  configuration had been observed.

## More Information

This ADR amends [ADR-0013](0013-stream-claude-events-ndjson-artifact.md),
whose broadcast stream it removes. Related: ADR-0057 (Claude output modelled only where read), ADR-0061 (price
Claude runs from session-spend), ADR-0063 (drop configured Claude `system`
subtypes from stdout).
