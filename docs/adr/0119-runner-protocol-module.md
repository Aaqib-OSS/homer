---
status: accepted
date: 2026-12-06
deciders: Homer maintainers
consulted: ADR-0006, ADR-0041, ADR-0047, ADR-0055, ADR-0066, ADR-0078, ADR-0082, ADR-0083, ADR-0094, ADR-0115
---

# ADR-0119: A `:runner-protocol` module between `:app` and `:homer-runner`

## Context and Problem Statement

`:homer-runner` is the external runner image an operator deploys to hosts that are not the Homer
server (ADR-0066). It pulled in `:app` for eighteen symbols — the protocol DTOs, the tar
pack/apply code, `UploadWalk`, `PathSafety`, `ProcessGroupSupport`, `Dumpability`,
`coRunCatching`, `DownloadMode`, the tag validator and two URL helpers — and `:app` is the whole
orchestrator. The runner's fat jar therefore shipped the Ktor server, the SQLite driver, the
Kubernetes and fabric8 clients and the SSH stack: several tens of megabytes and a large
dependency surface on a host that runs agent code, when the runner needs a JSON codec, tar and
`/proc` reads (ADR-0094's argument, applied to the runner image).

The ticket is GH #569. `:app` cannot be split for this: the shared code is a leaf of `:app`'s
layers, and the ~40 `:app` callers of `TarStreams`, `coRunCatching` and the protocol DTOs are not
going to be rewritten for the runner's sake.

## Decision Drivers

- The runner's jar must contain no Ktor server, SQLite, Kubernetes-client or SSH classes.
- The wire protocol and the runner CLI are unchanged (ADR-0066): this is a packaging change, not a
  contract change.
- `:app`'s callers, `:app`'s layer classification (ADR-0083) and the `homer.app.*` package layout
  should not move.
- A dependency that can come back must be caught by a machine, not by review (ADR-0082).
- One tar implementation, not two copies that drift (ADR-0047 rule 2 reads the runner's tar code
  as security-relevant).

## Considered Options

- **A new `:runner-protocol` module, moved files keeping their `homer.app.*` packages.**
- **Move the code into `:runner-protocol` and rename the packages** (`homer.protocol.*`), updating
  every `:app` caller.
- **Keep `implementation(project(":app"))` and trim the runner jar** with `shadowJar` excludes or a
  second `minimize` pass.
- **Duplicate the shared code** into the runner module.

## Decision Outcome

Chosen option: **"A new `:runner-protocol` module, moved files keeping their `homer.app.*`
packages."**

`:homer-runner` depends on `:runner-protocol` instead of `:app`, and `:app` depends on
`:runner-protocol` for the same code, so both jars carry one copy of each class. The packages are
split across two jars (`homer.app.runners` holds classes in both), which the JVM allows: neither
jar declares a JPMS module, and no class name exists in both. Keeping the names leaves `:app`'s
callers, its imports and ADR-0083's layer rows untouched.

The boundary is enforced, not documented: `RunnerBoundaryTest` collects the fully-qualified names
declared in `runner-protocol/src/main` and fails on any `homer.app.*` import in
`homer-runner/src/{main,test}` outside that set. Renaming the packages, the alternative above,
would have made the rule a one-line package check; the import check is stronger and survives a
later rename.

### Consequences

- Good: the runner jar drops the server, SQLite, Kubernetes, fabric8 and SSH classes; the runner
  image carries only what the runner runs. `unzip -l` over the fat jar, main against this change:
  108,834,708 bytes and 56,543 entries against 14,448,986 bytes and 7,451, with the entries under
  `io/ktor/server`, `org/sqlite`, `io/kubernetes`, `io/fabric8`, `org/apache/sshd` and `net/schmizz`
  falling from 12,207 to 0.
- Good: the `homer-runner` image target still builds from this tree and its jar still starts. The
  image build runs in CI on every pull request — the e2e job's `docker compose build` builds
  `app/Dockerfile` at `target: homer-runner` for its runner containers (`docker-compose.e2e.yml`),
  and the nightly dependency scan builds the same target — so a builder COPY set or jar glob the
  module split broke fails the run, not a release. The build's steps were also run by hand at this
  head: the builder stage copies `app/runner-protocol` (`app/Dockerfile`), its `gradlew
  dependencies` and `shadowJar` steps succeed, the jar the runner stage's glob copies is produced
  (`homer-runner/build/libs/homer-runner-*-all.jar`), and started the way the image's ENTRYPOINT
  starts it, that jar prints its usage and exits 0.
- Good: the moved code is a real module with its own tests, coverage floor and CRAP report
  (ADR-0082); `:homer-runner` cannot silently re-acquire `:app`.
- Bad: `homer.app.*` is split across `:app` and `:runner-protocol`. The classpath is still
  unambiguous, but a future JPMS migration would need to merge the packages.
- Bad: the moved code leaves PIT's `:app` scope, so its mutation coverage is no longer measured.
  PIT mutates `:app` alone; extending it is follow-up work, not part of this change.
- Bad: `RawFileReadRuleTest` scanned `:app` main alone when the module moved, so the `/proc` reads
  of the moved `ProcessGroupSupport` briefly fell outside it. The rule now scans `:runner-protocol`
  main beside `:app` main, with the allowlist entry for `ProcessGroupSupport.kt` restored.
- Bad: `ci.yml` packs test results by explicit path, so `:runner-protocol`'s results are not read
  by the `skipped-tests` check yet. Adding the module there is a workflow change and was left out
  of this ticket.
- Neutral: `HomerException` is `sealed` in `:app`, so the moved tar code cannot throw
  `RunnerTransferTooLargeException` any more. It throws a new
  `homer.app.runners.TransferTooLargeException`, mapped to `413` in `HttpPlugins` beside the
  payload-limit handler, and `SftpDownloadBudget` rewraps it into the existing domain exception
  so the SSH path's status and message are unchanged.

## Pros and Cons of the Options

### Option A — a new module, packages kept

- Good: no caller changes; `:app`'s architecture rules keep their scope.
- Good: one implementation of the tar code and the DTOs.
- Bad: split packages across two jars.

### Option B — a new module, packages renamed

- Good: no split packages; the boundary becomes a package-prefix rule.
- Bad: every `:app` caller, import and Konsist layer mapping changes for no behaviour gain; the
  diff buries the packaging change the ticket is about.

### Option C — keep the `:app` dependency and trim the jar

- Good: no new module.
- Bad: excludes are a deny-list; the next `:app` import re-adds what was trimmed, and the runner
  still compiles against the whole orchestrator.
- Bad: trimming a fat jar is not a dependency boundary — `:homer-runner` could call into `:app`
  services at any time.

### Option D — duplicate the code

- Good: no dependency at all.
- Bad: two tar implementations and two DTO definitions that drift; ADR-0047's path-escape bounds
  would have to be fixed twice.

## More Information

- ADR-0006 — the `:agentdebug` module, the precedent for carving a subproject out of `:app`.
- ADR-0066 — the runner wire protocol this module's DTOs implement.
- ADR-0055 — download modes; `DownloadMode` moved with the protocol.
- ADR-0041 — process groups; `ProcessGroupSupport` moved with the runner's process handling.
- ADR-0078 — `Dumpability`'s FFM reads of `/proc`, moved here and tested with
  `--enable-native-access`.
- ADR-0115 — adding `org.slf4j:slf4j-api` as an explicit dependency left
  `gradle/verification-metadata.xml` unchanged: the artifact was already resolved transitively.
