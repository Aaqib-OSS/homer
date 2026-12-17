---
status: accepted
date: 2026-11-12
amended: 2026-11-20, 2026-12-07, 2026-12-08
deciders: Lukáš Vlk
consulted: ADR-0041, ADR-0043, ADR-0047, ADR-0100
---

# ADR-0103: A lost exec channel kills the leftover command and fails the step — there is no reattach

## Context and Problem Statement

The Kubernetes runner runs every command over one exec websocket into the session's pod. The
channel can close without a `v1.Status` — an API server or proxy restart, an idle timeout — while
the pod and the command in it are still running. Homer then cannot see the command any more: it
cannot learn its exit status, wait it out, or bound what it does next. An issue proposal listed
three responses: report the loss, stop the leftover command, and optionally recover by reattaching
to files the command writes under `.homer/`. Reporting and stopping shipped; reattach was listed as
deferred or opt-in. Left unstated, that deferral reads as a pause — as if a channel loss left the
command alive for a reattach to come back to. This ADR records that it does not, and why the
rejected option stays rejected for now.

## Decision Drivers

- A channel death leaves the command unobservable: no Homer mechanism can read its exit status,
  apply its timeout, or bound what it does from then on. Leaving it running is unbounded work in
  the pod, with no owner left to stop it.
- The step already failed from the caller's point of view; a caller recovers by retrying, and a
  retry that re-runs the command is safe only if the previous incarnation is gone.
- Killing the command pod-wide reuses the abort path's existing kill (ADR-0041); any reattach
  mechanism would have to introduce per-command state in the pod (ADR-0043's exec-only transport
  is the only channel there is).
- Reattach changes every Kubernetes step — the process tree, signal delivery, disk use in the pod,
  streaming latency — and must not change what the command itself sees; the issue's compatibility
  notes make it opt-in at best.

## Considered Options

- **Kill and fail** — kill the leftover command pod-wide and fail the step with a reason naming
  the loss.
- **Wait for the channel to come back** — leave the command running, retry the exec, stream what
  remains.
- **Reattach via files** — each command writes its exit status and an output copy under `.homer/`
  in the pod; on a loss, a fresh exec waits for the exit file, bounded, and streams the remaining
  output from the file.

## Decision Outcome

Chosen option: **kill and fail**. On a channel lost while the pod still runs, the leftover command
is killed pod-wide (the same `kill -KILL -1` the abort path uses, ADR-0041) before the step fails,
and the step and the run's `runner.termination` carry the reason `ExecChannelLost` with the cause.
**There is no reattach: a command still running when its channel dies is killed, never waited
for.** This is a decision, not a pause — no reattach is planned, and a channel loss never leaves a
command alive on the chance of one.

Homer reports the loss instead of the command's outcome because it cannot know the outcome: a
command that really exited just before the channel died reads as `ExecChannelLost` too. That is
accepted — the alternative, waiting or reattaching, is the rejected option below.

The reattach option is **rejected for now, not abandoned**: if it is ever built, it ships
separately and opt-in via a runner setting (the issue's own compatibility notes require it), and it
must then consciously undo this ADR's kill-first behaviour and the `ExecChannelLost` failure
semantics for the steps it opts in.

A loss that happened *before* the command started is a different case, and the 2026-12-07
amendment answers it without undoing any of this: nothing that started is ever run again.

### Consequences

- Good: no run leaves an unobservable command running in the pod; every step's end is Homer's own
  doing, and a retry cannot overlap the command it retries.
- Good: the failure is reported with its cause and the pod's last event, so an operator needs no
  server log to tell a lost channel from a failed command.
- Bad: a command that finished just before the loss reports `ExecChannelLost` instead of its exit
  code; the caller retries a command that may have half-done its work. Callers whose steps are not
  idempotent get no recovery here.
- Bad: reattach, when someone wants it, must undo a documented decision and its tests, not extend
  a deferred one.

## Amendment (2026-11-20): a status without an exit code is a lost channel

A channel loss is wider than a close without a `v1.Status`. client-java reports three endings alike,
as the exit value `-1`: a close with no status, a status it cannot parse, and a `Failure` status
that carries no exit code. The main case is the last one: current API servers report a lost
connection to the kubelet as a `Failure` status with no exit code, not as a status-less close.
Homer cannot tell these endings apart, and none of them carries the command's outcome, so every
negative exit value counts as a lost channel: the step gets the `ExecChannelLost` diagnostics, and
the leftover command is killed pod-wide first, as decided above. A real exit code is 0–255.

- Bad: an exec that never started (its binary missing, say) also reports `ExecChannelLost` and runs
  the pod-wide kill. Its step fails either way; the kill reaches only the run's own earlier
  leftovers, since the pod is the run's own.

### Amendment (2026-12-08): the three endings are recorded, not only collapsed

The three endings above are no longer indistinguishable in the record. Homer opens the exec
websocket itself — client-java's listener is handed neither the close code nor the status frame —
and records which of them happened as `homer.exec.loss_kind` on the step's `command_execution_N`
span: `no_status_close`, `unparsable_status`, `failure_status_no_exit` or `client_closed`. The same
record rides the run's `runner.termination` as `execLoss`, with the close code and reason, the
`v1.Status` frame the pod sent, the channel's open time, its stdout and stderr byte counts and
whether Homer closed its stdin. Every text field is redacted and one-lined before it is stored, so
no env value and no exec URL reaches a span, a log or the status API.

This changes what is recorded, not what is decided: a negative exit value is still a lost channel,
the leftover command is still killed pod-wide, and the step still fails `ExecChannelLost`. No
reattach, retry or recovery path was added.

The alternative rejected here was changing client-java instead of building the request in Homer:
either upstreaming a listener seam that hands the caller the close code and the raw status frame,
or forking the client. Upstreaming was rejected because the diagnostics are needed now and the
seam would land on the client's own release schedule, outside Homer's control, if it was accepted
at all. Forking was rejected because Homer would then own the client's whole SPDY and
authentication behaviour to fix one observability gap. Building the exec request itself while
keeping client-java's frame handler inverts that trade: the owned surface is the small, stable
request format the kubelet answers, not the framing logic, and the pinned client still parses the
status frame Homer captures on the way past. The accepted cost is that Homer tracks the client's
exec request format across its upgrades.

## Amendment (2026-12-07): a loss before the command started is retried, opt-in

Most of the observed losses are not the case this decision was written for. An env-file upload
whose channel dies mid-transfer, and a command whose channel dies in the first second after the
session opened, are both the same ending as any other loss — a negative exit value (2026-11-20
amendment) — but neither leaves a command Homer has to chase: nothing of the step has run yet, or
nothing can tell whether it has. They are answered differently from here.

- **The env-file upload is re-sent.** The write is idempotent (the same bytes to the same path, and
  the launcher removes the file before sourcing it), so a lost channel is retried on a fresh exec,
  bounded to three attempts with 250 ms and 1 s between them, and never a kill. A real exit or a
  channel that hangs is not retried.
- **A command lost before it started is re-run, under `retryUnstartedExec: true`.** The launcher of
  each command first takes a claim: a `mkdir` of a fresh 128-bit-random path in the pod's runtime
  directory (the pgid file's, ADR-0108). After a loss the same `mkdir` answers Homer — exit 0 means
  the pod still lacks the claim, so no launcher of that attempt ran the argv; exit 1 means the
  claim exists, so one did. Only on the first answer is the command re-exec'd, once per step and at
  most three times per session, within what is left of the step's timeout, on a fresh claim.
- **The pod-wide kill is skipped only on that answer.** Every other loss — including a claim check
  whose own channel was lost, ran out its bound, or exited otherwise, read as taken — still kills
  the leftover command and fails the step `ExecChannelLost`, exactly as decided above.
- **A late launcher cannot run a second copy.** The check's `mkdir` creates the claim, so a
  launcher from the lost attempt that resumes after the check finds it taken and exits 125 without
  exec'ing. "The claim exists" can therefore only mean a launcher got there first, never that the
  argv ran twice. **A claim Homer won stays in the pod for the life of the session**: it is never
  removed, so the launcher of the lost attempt is refused whenever it resumes — after the re-exec,
  after any later step. Only the claim of a command that *returned an exit status* is removed, by
  the next launch: the exit shows that attempt's exec has ended, so no launcher of it is still in
  flight behind the claim. The exit is not itself proof the argv ran — a launcher that finds its
  claim taken exits 125 without exec'ing — the safety is in what is never listed: a claim Homer
  won, or could not answer for, whose launcher may still run.

The claim gates whether a command runs, and it lives in a directory the agent can write, so
ADR-0047 rule 2 applies at the point of use: the name carries 128 random bits an agent cannot guess
or pre-empt, the launcher's own `mkdir` is the only thing that takes it, and a planted claim under
another name does not count. The check creating the claim is what makes the losing race safe. The
name is random, not secret — an agent in the pod can list the runtime directory — and both things
it can do with a claim stay inside the run's own pod: removing a live claim buys at most one re-run
of the agent's own command, and planting a claim makes the agent's own command exit 125.

This is not the reattach rejected above. Nothing is waited for, no per-command state is read back,
and no command that started is run again: the lost attempt's channel is destroyed, and a re-exec
happens only when the launcher proved the argv never ran.

The run's `runner.termination` records which case it was, as `launched`: `false` when the claim
proved nothing started, `true` when it was taken, `null` when the opt-in is off, the answer was
unknown, or Kubernetes stopped the pod. The step error names the case in words — *before the command
launched*, *while the command was running*, *while the pod was running*, or *whether the command
launched is unknown*.

- Bad: with the opt-in on, every step spends one more exec and leaves directories in the pod's
  runtime directory. The claim of a command that returned an exit status is removed by the next
  launch; a claim Homer won, or could not answer for, is never removed, and the last step's claim
  outlives the session's launches — one empty directory per lost attempt, plus one for the last
  step, all bounded by the re-exec caps.
- Bad: `launched` is Homer's reading of a `mkdir`, not the command's own record. A loss after the
  launcher took the claim but before the argv ran reads as launched and is not re-run; the step
  fails either way, so the cost is a retry the caller makes by hand.

## Pros and Cons of the Options

### Wait for the channel to come back

- Good: no kill of a command that may have been about to exit; the outcome could still surface.
- Bad: unbounded — a proxy restart may not heal within any bound Homer could wait, and the command
  runs unsupervised meanwhile, past its own timeout's enforcement point.

### Reattach via `.homer/` exit-status and output files

- Good: a long-running command survives a channel loss and reports its real exit code and full
  output; retries shrink to genuine failures.
- Bad: it wraps every command in the pod, changing the process tree and signal delivery (timeouts,
  graceful stops), adding disk use an agent-writable directory can inflate, and adding streaming
  latency; it must survive the exec-only transport and stay opt-in (ADR-0043, ADR-0047 rule 2 for
  the agent-writable files it would read). A change to every step is not a fix for a reporting bug.

## More Information

- [Issue #146](https://github.com/livesport/homer/issues/146) — the lost-channel issue whose item 3
  this defers.
- [ADR-0041](0041-process-group-reaping-on-kill.md) — the pod-wide kill path reused here.
- [ADR-0043](0043-k8s-sync-workspaces.md) — the exec-only transport reality any reattach must fit.
- [ADR-0100](0100-kubernetes-job-workload-and-pod-run-limit.md) § Security — the two provenance
  classes of `runner.termination`, covering `ExecChannelLost`'s executor-built message.
