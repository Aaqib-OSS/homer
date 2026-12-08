# runners/CLAUDE.md

Dev guide for the runner subsystem (`homer.app.runners`). Project-wide rules
live in the root [`CLAUDE.md`](../../../../../../../../CLAUDE.md) and apply here too; the
cross-cutting backend guide is [`app/CLAUDE.md`](../../../../../../../CLAUDE.md). This file is
canonical for the runner contract, the claim queue and the external
pull-runner model (root §9). It is backend-agnostic: it describes the
primitives every runner implements, with ssh / kubernetes / external as
examples under one contract.

Part of the code this contract is written against lives in the
[`runner-protocol`](../../../../../../../runner-protocol/) module instead, under these same
`homer.app.*` packages: the protocol DTOs (`RunnerProtocol`, `RunnerOp`, `ClaimResponse`, …), the
tar pack/apply code (`TarStreams`, `TarExtraction`, `TarRequests`, `UploadWalk`, `BoundedTarInputStream`),
`DownloadMode`, `PathSafety`, `ProcessGroupSupport`, `Dumpability`, `coRunCatching`,
`RunnerTagValidation` and `isHttpsOrLoopbackHttpUrl` — the module `:app` and `:homer-runner` both
depend on (ADR-0119). Edit them in `app/runner-protocol/src/main/kotlin/homer/app/...` and run
`:runner-protocol:test`; the server-only side (`RunnerSession`, the local / ssh / kubernetes
runners, `ExternalRunnerDomain`, `RunnerProtocolRoutes`, `SftpDownloadBudget`) stays here.

## Runner contract (lifecycle primitives)

`Runner.openSession` provisions only (connect/auth for ssh, pod
or Job create for kubernetes, nothing for local). `RunnerSession` exposes
mechanism primitives with no-op defaults — `createWorkspace()`
(returns env overrides, e.g. `HMR_*` paths translated to the remote
layout), `upload(local, remoteRelative, excludes = [])`,
`download(remoteRelative, local, mode)`, `cleanWorkspace()`, `shell`,
`close()` — plus the optional `runDeadline` (the backend's soft and hard run
deadline, `softEpochSec`/`hardEpochSec`; the Kubernetes session reports it from
the pod's start time when `gracefulStopSeconds` is set, every other runner keeps
the null default, and callers must branch on null). An `upload` override must honour `excludes` — the agent-dir
upload passes the nested-agent excludes (ADR-0068); the local runner's
no-op default ignores them because it copies nothing. `download`'s
`mode` is a `DownloadMode` (`OVERLAY`/`OVERWRITE`/`MIRROR`) — `MIRROR`
extracts then prunes local extras, but only after a fully confirmed
successful download (ADR-0055). A tar-backed `download` applies each
entry's executable bit as `0755`, everything else `0644` (git-style,
never the raw bits — a tar is attacker-controlled); an `OVERLAY`-skipped
existing file keeps its own mode, and an entry whose mode cannot be
normalized is refused (both the link and, for a write-through dangling
link, the destination the write landed on are deleted, the extract
failed) rather than left with its pre-existing mode — a non-POSIX
target, which has no mode to normalize, still extracts bytes-only. A tar-backed
`download` also packs under a byte budget: `TarStreams.pack` takes a `TarPackRequest`
(`TarRequests`), whose optional `maxBytes` the reference instance sets to
`TarStreams.MAX_PACKED_BYTES`
(1 GiB, the same ceiling an extraction spends), failing the op with a fixed
reason past it and deleting the temporary archive (ADR-0047 rule 4, CWE-400). Only the
local runner keeps all of those no-ops; ssh implements the transfer primitives
(`upload`/`download`) over SFTP (ADR-0032) and `cleanWorkspace` as one
`rm -rf` over the exec channel with the SFTP walk as fallback
(ADR-0067), kubernetes the transfer primitives over tar-over-exec into a
pod-local emptyDir and keeps the `cleanWorkspace` no-op (the emptyDir dies
with the pod) (ADR-0043). Full-run sync
*policy* (upload workspace + agent dir, artifacts-overlay /
workdir-mirror-if-kept download, `clearAfterFinish` sweep, best-effort
semantics) lives in `AgentExecutor`, not in runners. Runner-level
`extraUploads` (ADR-0042, adopted unchanged by the kubernetes runner
per ADR-0043 and by `!<external>` domains, which have no `syncExcludes`)
ride the same split: the session exposes the
specs and repoints each entry's `env` in `createWorkspace()`;
`AgentExecutor` uploads them with the workspace + agent dir,
`RunnerCmdExecutor` right after `createWorkspace()` and before checks.
The agent-dir upload itself passes root-anchored excludes for nested agent
directories, computed by an exact, uncapped walk of the parent at upload time
(`AgentDirs.nestedAgentDirsUnder` — never the capped discovery walk or the
catalog; symlinked directories are excluded outright) — a parent's upload
carries none of its children (ADR-0068, an
ADR-0047 boundary enforcement; an `upload` override must honour them).
`session.metadata`
(e.g. `pod.name`) is stamped onto command-execution spans. See
ADR-0033.

**The ssh and kubernetes session payloads stay separate types.**
`SshSessionSpec` and `KubernetesSessionSpec` carry the same fields plus a
Kubernetes-only `env` map and share `sessionSpecText`, but each is built from
its own backend's session and the two
runners may be retired independently, so one shared `SessionSpec` was rejected
as a premature abstraction; a field added to either spec must be added to
`sessionSpecText` too, or it vanishes from the rendered text.

**A lost Kubernetes exec channel** is diagnosed in
`KubernetesShellExecutor.exitCodeOf`, after `failIfPodStopped`: a pod
Kubernetes stopped keeps its own termination reason. A loss on a
running pod kills the leftover command pod-wide (`killInsidePod`, ADR-0041)
and fails the step `ExecChannelLost` — never a reattach: a command still
running is killed, not waited for. An env-file upload is re-sent when
its channel dies, and `retryUnstartedExec: true` re-execs a command whose
launcher never took its claim (the `mkdir` proves nothing ran); anything else
kills, and `launched` names the case (ADR-0103).

Every run reaches a runner through the claim queue (ADR-0066):
`RunnerRegistry.forAgent(agent)` returns a `QueuedRunner` whose
`openSession` enqueues a `ClaimRequest` (filter = alias or tag set) into
`RunnerClaimQueue` and awaits it under the claim TTL. The one exception:
with `server.localRunner.enabled: false` no local consumer exists and
`forAlias("local")` throws a `ConfigurationException` before anything is
queued, rather than letting the claim wait out its TTL (ADR-0095). One
`StaticRunnerConsumer` per configured runner (started once from
`Application` on the application scope) takes the oldest matching request
when it holds a free permit (`concurrency`), opens the
real session in a child coroutine, and hands it back wrapped in
`PermitReleasingSession` so the permit returns on `close()`.

The consumers are stopped via `RunnerRegistry.stop()` **after** the
shutdown drain, not before it: they stay claiming through the drain, so a
run queued at SIGTERM still gets a claim and finishes inside
`shutdownDrainSec`. The drain excludes the consumer loops from the jobs it
joins, by `Job` identity through `consumerJobs()`, since their loops never
complete on their own. See ADR-0102. Never call a
backend's `openSession` directly from a run path; `RunnerRegistry.get`
is for consumers and diagnostics only. Tests that construct a
`RunnerRegistry` and resolve runners must call `start(backgroundScope)`
(or a real scope under `runBlocking`), otherwise `openSession` waits for
the full claim TTL.

A consumer with no match parks in `take()`. A new request wakes at most
one parked consumer: the matching one that claimed least recently (ties:
the oldest waiter), and reserves the request for it, so a fresh `take()`
skips it. The reservation already counts as that consumer's claim, so an
instance with several parked polls does not take a whole burst. A woken consumer that leaves without claiming it (cancelled,
timed out, or no longer matching) hands the reservation to the next
parked match. Claim records are one entry per registered consumer,
removed on `unregisterConsumer` (ADR-0096).

- **Constraint:** the claim CAS (`tryClaim()`) stays in the taker's own
  `take()`, never in `submit`: the claim route's long-poll relies on
  nothing suspending after the claim inside `take()`. Enforced by
  `RunnerClaimQueueTest#a reserved waiter cancelled before it resumes hands the request on`.

A run whose agent declares `runnerAffinity` (`{group, waitSec}`) carries a
`ClaimAffinity`: the key is `(rootProcessId, group)` — the flow root from the
run's own Homer-stamped session params (ADR-0058) — and `RunnerAffinityMemory`,
an in-process LRU+TTL, resolves it to the instance that claimed the flow's
previous run. A matching consumer that is not that instance passes the request
over until `waitSec` passes, and the preferred instance takes it ahead of older
requests it also matches; the run is claimable by anyone at once when the
preferred instance is unregistered, draining or filter-mismatched, and the wait
is clamped to the claim TTL. A consumer that has jumped `MAX_JUMPS` requests in
a row must take the oldest match, so a preference cannot starve an agent that
declares none. Identity is the consumer's `affinityInstance`: a static runner's
alias, an external instance's registered name qualified by its domain, and null
for a nameless instance, which therefore records nothing. The preference is
scheduling state only — no run record or response field carries it (ADR-0077,
ADR-0099).

An `!<external>` domain (`ExternalRunnerDomain`) is a `Runner` only for the
facets `QueuedRunner` reads; its sessions are created by
`ExternalRunnerDomain.deliverClaim` when an instance's long-poll takes a request
(the claim route, `RunnerProtocolRoutes`, only calls it and answers with the
returned `ClaimResponse`, or with `204` when the run stopped waiting). An
`ExternalRunnerSession` turns each primitive into one `RunnerOp` in its
`OpMailbox`; the instance drains ops through `next` and answers with
`OpResult`s, tars ride the `tar` routes through `TarStreams`, and command
output arrives as ordered chunks through `OutputSink` into the usual
`cmd_N.out`/`cmd_N.err` files, so nothing above the session changes. A `cmd`
result reports one past the last `seq` each stream posted or gave up posting (a
chunk abandoned after its retries is counted, so a lost one reads as a short count,
never as a complete one), and the instance finishes posting before it reports its
exit — or gives up on a stalled drain once the bounded wait expires, logging one
warning naming the session, op, stream and count, and such a chunk reaches no count
at all. A result missing a count (runner older than 1.37.1) fails the step. A count ahead of what
`OutputSink` holds gets one wait; if still ahead, the step fails as *output incomplete*, never
a clean exit over truncated output; a count the drain gave up on matches, so the
instance's warning is the only trace of the missing tail. A graceful stop rides two more ops
(ADR-0108): `cmd` carries an optional `interruptGraceSeconds`, and `interrupt`
stops the running command — SIGINT its process group, kill after the grace its
`cmd` carried — with the `cmd` result reported as usual; the reference instance
clamps the grace to its own bound, so a peer-supplied value cannot pin its reap.
At registration a domain validates an instance's optional `name` and `version`
against the same tag shape (`RunnerTagValidation.PATTERN`): the `version` is a
build tag, not full semver, so a compliant-semver value with build metadata
(`1.42.0+build.5`) is refused with `422` — a deliberate restriction, recorded
here in place of an ADR amendment. The rejected alternative was bound-only
validation (accept any string, cap the length, sanitize at render): it would
have put runner-written text into logs and the console admins' status view
verbatim, where the tag shape makes the stored value safe as-is (§12).
The routes are mounted outside `authenticate(...)` next to `callbackRoutes`: a
domain token is a separate principal class (§12). The registry runs a
heartbeat sweeper that drops silent instances and fails their runs.

**The reference pull runner reports its build, not its host.** The version
`homer-runner` sends at registration is stamped at build time into a
classpath resource (`homerVersion` Gradle property, else the `HOMER_VERSION`
environment the release workflow already passes for the images — ADR-0093 —
else `dev`) and read only from that resource. The alternatives were rejected
for one reason: a version read from run-time configuration (as the *server*
reads its own `HOMER_VERSION` env) or from the jar's `Implementation-Version`
manifest attribute would make the reported value a property of the host or of
the packaging step, and it is only meaningful when every host running the
same jar reports identically. A build without release information reports
`dev` everywhere for the same reason — the fallback lives in the build
default, never in per-runner config. The server still validates whatever
arrives against the tag shape (`ExternalRunnerDomain.validatedVersion`),
since the field is runner-written (ADR-0066 keeps it optional).
