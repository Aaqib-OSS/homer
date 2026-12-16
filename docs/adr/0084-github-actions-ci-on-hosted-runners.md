---
status: accepted
date: 2026-10-14
deciders: Lukáš Vlk
amended: 2026-11-15, 2026-11-20, 2026-11-22, 2026-12-02, 2026-12-03, 2026-12-16
---

# ADR-0084: GitHub Actions CI on GitHub-hosted runners, without Artifactory

## Context and Problem Statement

Homer is moving from a private upstream repository to a public GitHub
repository. The upstream pipeline runs on the team's own runners and resolves Gradle through an in-cluster
Artifactory proxy, added because Maven Central rate-limited (`429`) the
office's shared egress IP. A public repository takes pull requests from forks,
and a fork's workflow runs code that nobody has reviewed. The per-commit checks
need a home that is safe for that code and that does not reintroduce the
`429`.

## Decision Drivers

- Fork pull requests must get the full per-commit checks without any secret:
  GitHub withholds secrets from them, and any credential they could reach is
  exposed to code nobody has reviewed.
- Unreviewed fork code must not run on the team's own infrastructure or network.
- Maven Central must not rate-limit CI again.
- The checks and their gate semantics stay those of the upstream pipeline
  and ADR-0082.

## Considered Options

- GitHub-hosted runners, resolving from Maven Central with the Gradle cache in
  GitHub's Actions cache.
- Self-hosted runners on the team's infrastructure, keeping Artifactory.
- GitHub-hosted runners that trigger the existing upstream pipeline and wait
  for its result.

## Decision Outcome

Chosen option: **GitHub-hosted runners without Artifactory**
(`.github/workflows/ci.yml`). Every job runs on a fresh VM, so fork code never
reaches the team's network. No job needs a secret, so fork pull requests run
the same checks as maintainers' branches. The `429` came from one egress IP
fetching an uncached dependency graph on every job. Hosted runners have
different IPs, and `setup-gradle` restores the Gradle user home from the
Actions cache. Maven Central is therefore contacted only when dependencies
change. `setup-gradle` writes that cache only from the default branch, so a
pull request cannot seed entries that `main` later reuses. This matches the
Artifactory build cache's protected-refs-only rule.

The Artifactory gate stays in the Gradle settings for builds that set
`ARTIFACTORY_URL`, `ARTIFACTORY_USER` and `ARTIFACTORY_TOKEN`, such as the
upstream pipeline during the migration. Its origin moved from a literal host into
`ARTIFACTORY_URL`, so the public tree names no internal host. Anything but a
bare `https://` origin (another scheme, a path, embedded credentials) fails the
build (`ArtifactoryTransportTest`).

Until development moves to GitHub, GitHub is a one-way mirror of the upstream `main`,
fed from a single initial commit by a CI job; see
[ADR-0085](0085-one-way-github-mirror-during-migration.md).

Self-hosted runners were rejected because they would run fork code inside the
team's network. Triggering the upstream pipeline was rejected for the same reason, and it
would also need a credential that fork pull requests do not receive.

### Consequences

- Good: fork pull requests are checked automatically; nothing they run can
  read a secret or reach internal hosts.
- Good: no runners or proxy to operate for the public repository.
- Bad: the upstream merge-request widgets (JUnit, coverage, Code Quality) have
  no GitHub equivalent here. Reports are workflow artifacts, and the quality gate
  marks warn-mode findings with an annotation instead of "passed with warnings".
- Bad: if Maven Central throttles GitHub's runner IPs, the fallback is a mirror
  in the settings scripts, not a new proxy.
- Neutral: E2E runs in parallel with the unit-test jobs instead of after them.
  Hosted minutes are free for a public repository, and feedback comes sooner.
- Neutral: image publishing (`release.yml`, GHCR on a semver tag), Pages
  (`pages.yml`) and the scheduled checks (`nightly.yml`: dependency check,
  mutation runs) are ported. While the repository is private, Pages is skipped,
  as the organization's plan does not serve it, and the schedule does not run,
  to keep Actions minutes for per-commit CI. Releases publish only from a
  protected ref (`github.ref_protected`), as the upstream pipeline requires a
  protected tag, so
  the tag and `main` rulesets are what allow a release once the repository is
  public. The Slack release announcement is not ported.

## Amendment (2026-11-15): the build history the backend guide used to carry

`app/CLAUDE.md` § Build commands carried the history behind the build it
describes. It is recorded here, so the guide keeps the commands and points at
[`docs/quality-checks.md`](../../docs/quality-checks.md) for the report commands.

**CI resolves from Maven Central, with the Gradle cache in GitHub's Actions
cache, and sets no Artifactory variable** — the decision above. The Artifactory
proxy and its remote build cache remain an optional path for other environments,
on only when all three of `ARTIFACTORY_URL` (a bare `https://` origin; a path or
embedded credentials in it fail the build), `ARTIFACTORY_USER` and
`ARTIFACTORY_TOKEN` are set. Inside a Docker build the three are BuildKit secrets,
never an `ARG`/`ENV` (root §12 rule 7), and the e2e runner keeps them as run-time
environment; `ArtifactorySecretExposureTest` guards both halves. The remote cache
is pushed only when `CI_COMMIT_REF_PROTECTED` is `true`, matching the
protected-refs-only rule recorded above. The operator-facing half is
[`DOCKER.md`](../../DOCKER.md) § Artifactory build secrets.

**A cold or `--rerun-tasks` build that dies in codegen** with
`OutOfMemoryError: GC overhead limit exceeded` is the Kotlin daemon's heap, not
the test the failure names: check the live daemon's `-Xmx`
(`ps | grep KotlinCompileDaemon`) before blaming anything else, because a daemon
already running with a **larger** heap is reused and its settings come from
[`gradle.properties`](../../app/gradle.properties) (`kotlin.daemon.jvmargs`). detekt
left the `homer-app-tests` build for its own job for the same reason — its
Analysis API loads into the Gradle daemon and that job ran out of memory
(ADR-0082).

## Amendment (2026-11-20): the optional Artifactory build path is retired

The decision above kept the Artifactory gate for builds that set `ARTIFACTORY_URL`,
`ARTIFACTORY_USER` and `ARTIFACTORY_TOKEN`, "such as the upstream pipeline during the migration".
The migration is over ([ADR-0085](0085-one-way-github-mirror-during-migration.md)), and no
supported build sets the three. The path is removed:

- the plugin and dependency repository gates in both settings scripts and
  `gradle/artifactory.settings.gradle.kts`;
- the remote build cache, which pushed only when `CI_COMMIT_REF_PROTECTED` was `true`: a GitLab CI
  variable that ended with the upstream pipeline, so nothing wrote the cache any more;
- the BuildKit secret mounts in `app/Dockerfile` and `app/e2e/Dockerfile`, the `build.secrets` and
  the E2E runner's run-time pass-through in `docker-compose.e2e.yml`;
- `DOCKER.md` § Artifactory build secrets, and the tests that guarded the path
  (`ArtifactoryTransportTest`, `ArtifactorySecretExposureTest`).

The accepted risk of the E2E runner holding the credentials, AR-03 in `SECURITY.md`, goes with the
pass-through; its id is not reused. Every build now resolves from Maven Central and the Gradle
Plugin Portal, as CI already did, and Gradle dependency verification
([ADR-0115](0115-gradle-dependency-verification.md)) checks what they serve. CI's Gradle cache is
`setup-gradle`'s, which only the default branch writes. An environment that meets the `429` again
has the Gradle user-home cache as its remedy, as CI does, not a proxy in this repository.

> **Amendment (2026-12-03) — plugins resolve from Central first.** Both builds list Maven Central
> before the Plugin Portal for plugins too, and the order decides which marker bytes verification
> checks ([ADR-0115](0115-gradle-dependency-verification.md), amendment 2026-12-03).

## Amendment (2026-11-22): a release resolves its Gradle dependencies once per run

The `429` came back in the Release workflow: the `1.44.0` run lost one of its six `app/Dockerfile`
image builds to `Too Many Requests` from Maven Central, and a failed platform build skips every
index. Those builds each resolved the whole graph at the same moment with nothing cached, because a
release takes no cache another run wrote: `setup-gradle`'s cache, which CI uses, is written by the
default branch, and a release must not build from it.

The remedy named above is applied within one run instead. Job `gradle-deps` of `release.yml` builds
`app/Dockerfile` stage `gradle-home-export` from the release commit, with no cache and up to three
attempts, and uploads the builder's `caches/modules-2` and wrapper distribution (without the lock
files Gradle's cache-copy rules exclude) as artifact `gradle-home`. The `app/Dockerfile` image
builds of the same run download it and pass it as build context `gradle-home`, which stage
`builder` copies into the Gradle user home before it runs Gradle. Stage `gradle-home` is empty, so
every build that passes no such context (compose, the E2E image, a local build) resolves as before.

- Good: a release downloads its dependencies in one job instead of six concurrent builds. An image
  build resolves the graph with no request at all and downloads nothing; Gradle's signature
  verification still checks each cached `.asc` against the repository (about 375 conditional
  requests per build, also with `--offline`), so `gradle-deps` and every push retry a failed build
  with a backoff rather than failing a platform build.
- Good: the seed is data of the same run, built from the same commit; Gradle dependency
  verification ([ADR-0115](0115-gradle-dependency-verification.md)) still checks every artifact
  where it is used. `ReleaseWorkflowGateTest` fails on a cache another run wrote in `release.yml`.
- Bad: the image builds wait for `gradle-deps`, which compiles the backend once more, so a release
  takes several minutes longer.
- Neutral: the seed is resolved on amd64 and reused on arm64; no dependency of the build differs by
  architecture, and one that did would be fetched by the arm64 build as before.

## Amendment (2026-12-02): CI's image builds seed their Gradle cache, and Gradle retries a `429` longer

Maven Central throttles GitHub's runner IPs after all. Between 2026-11-28 and 2026-12-02 its `429`
failed 15 CI jobs: `homer-app-tests` 6 times, `homer-e2e` 5, CodeQL's `Analyze (java-kotlin)` 3 and
`homer-app-detekt` once. The quality gate failed with them whenever E2E left no report. A warm
cache does not avoid the requests: signature verification still checks each cached `.asc` against the
repository (the 2026-11-22 amendment above). And the E2E image builds had no cache at all, so every run
resolved the whole graph from Maven Central in several builds.

Two changes, short of the mirror the Consequences above name as the fallback:

- **Gradle retries for longer.** `app/gradle.properties` sets
  `org.gradle.internal.repository.max.tentatives=5` and `org.gradle.internal.repository.initial.backoff=2000`
  as `systemProp.` entries: 5 attempts, waiting 2, 4, 8 and 16 seconds, where the default is 3 attempts
  from 1 second. Gradle reads both with `Integer.getInteger`, so the file's earlier
  `org.gradle.internal.repository.max.tentatives=5`, which had no `systemProp.` prefix, never took
  effect. They are internal properties of Gradle's dependency resolution, verified in Gradle 9.6.1. A
  Gradle upgrade that renames them falls back to the default, which only costs retries, so a Gradle bump
  re-checks that the names still exist. The file is copied into every image build, so the retries apply
  there too.
- **CI's E2E image builds start from a Gradle cache.** `app/e2e/Dockerfile` gains the empty stage
  `gradle-home` that `app/Dockerfile` already has, and `docker-compose.e2e.gradle-home.yml`, which only
  CI layers over the E2E stack, passes each build the matching half of a seed: `app/` to the
  `app/Dockerfile` services, `e2e/` to the test runner. Job `homer-e2e` restores the seed with
  `actions/cache/restore`, keyed by the hash of the Gradle build files, and falls back to the newest
  seed when the key misses. Only a push to `main` whose key missed saves a new one, as only the default
  branch writes `setup-gradle`'s cache. That run exports stage `gradle-home-export` of the builder, from
  this run's layers. It copies the test runner's Gradle home out of the stopped container, which also
  holds the test runtime classpath. Both go through `tools/ci/gradle-home.sh`, the recipe `gradle-deps`
  now calls too, so the two seeds are built and stripped of lock files the same way.

- Good: an E2E run downloads only what changed since `main` last saved a seed, and every Gradle build,
  inside an image or not, outlasts a `429` that clears within half a minute.
- Good: a pull request reads the seed and never writes it, so it cannot plant anything that `main`
  reuses. Dependency verification ([ADR-0115](0115-gradle-dependency-verification.md)) still checks
  every artifact where it is used. A lost race to save a seed fails nothing.
- Good: `E2eGradleCacheGateTest` fails when any of this breaks silently: an unprefixed retry property,
  a built E2E service the override misses, a Gradle run before the seed copy, or a save outside a push
  to `main`.
- Bad: a throttled build waits up to 30 seconds for each request that keeps failing, before it fails
  as before.
- Bad: the signature checks' requests remain, so a long throttle still fails a job. If the `429` keeps
  coming back, the mirror in the settings scripts is the next step.
- Neutral: a release that calls `ci.yml` reads the seed in its E2E job too, but never saves it. The
  images a release publishes come from `release.yml`'s own builds, which take no such cache
  (`ReleaseWorkflowGateTest`).

## Amendment (2026-12-03): the rulesets are tracked as code (GH #518)

The merge rules on `main` and the tag rule lived only in the repository's settings, so a renamed or removed job could drop out of the required checks, or block every merge, unnoticed until a pull request hit it. The three rulesets are exported to `.github/rulesets/` in the form GitHub's ruleset import reads, without the repository's ids. `RulesetGateTest` fails when a required check is no job a pull request runs, when a required matrix job would report only as `name (leg)`, when a required status outside GitHub Actions is not on its list, and when no pull request runs the code scanning tool the ruleset waits for.

- Good: renaming or removing a required job now fails the change that does it.
- Bad: the settings stay the source GitHub enforces. A change made there must be exported again (`gh api repos/livesport/homer/rulesets/<id>`, keeping `name`, `target`, `enforcement`, `conditions`, `bypass_actors` and `rules`); nothing compares the files with the live settings.

## Amendment (2026-12-03): `setup-gradle` keeps the POMs it used to clean away (GH #523)

Jobs that restored main's Gradle cache still sent about 150 requests to Maven Central and the Gradle Plugin Portal a run, which a `429` fails. A probe of `homer-app-tests` from main's cache found them all for metadata files, 147 of them POMs, and found the restored cache holding each module's jar and signatures but not its POM. `setup-gradle` cleans the Gradle user home before it saves the cache (`cache-cleanup: on-success`, its default), deleting what Gradle did not record as used. Gradle answers dependency metadata from its parsed metadata cache, so the POMs look unused, while dependency verification ([ADR-0115](0115-gradle-dependency-verification.md)) checks every one and downloads it again. Every `setup-gradle` step now sets `cache-cleanup: never`; `E2eGradleCacheGateTest` fails one that does not.

- Good: a job from a warm cache no longer downloads metadata. The probe saw 4 `.asc` requests in that job, not the 375 conditional `.asc` requests the 2026-11-22 amendment measured; that figure was measured in the image builds, which this change does not touch.
- Bad: the cache keeps the dependency versions a bump replaced, until its key changes, so it grows between key changes.

## Amendment (2026-12-03): the Actions cache is pruned nightly (GH #529)

The repository's Actions cache held 10,125 MiB in 238 entries on 2026-12-03, at GitHub's 10 GB per-repository limit, where GitHub evicts the least recently used entries. Evicting a Gradle dependency entry would make the next jobs download the whole graph, the burst that draws Maven Central's `429`. Most of the space was superseded entries whose loss costs no request: Gradle transforms and build-cache entries, CodeQL TRAP caches, a dependency-check NVD copy per run, an older E2E seed, and caches of closed pull requests.

Job `cache-prune` (Nightly, daily) runs `tools/ci/cache-prune.sh`, which deletes two kinds of entry:
- every cache of a closed pull request;
- on `main`, in those families only, every entry not accessed for two days except the family's most recently accessed one.

The Gradle dependency, wrapper and user-home entries are no family of it. The first run would have deleted 114 entries, 2,533 MiB. The job holds `actions: write` for the deletes, which nothing else in the workflow has.

- Good: superseded entries leave before GitHub's eviction reaches the ones a build needs.
- Bad: a family entry idle for two days that a job would still have restored is recomputed; none of them is downloaded from Maven Central.
- Bad: the families are an allowlist kept by hand. A family a workflow adds or renames is never pruned until it is listed, so the cache grows as before. The choice errs that way on purpose: an unlisted key is never deleted.
- Neutral: `gh` cuts a listing at its limit without saying so, so the script refuses to prune when either listing reaches 1,000 entries; a truncated open-PR list would make an open PR look closed.

## Amendment (2026-12-16): both builds resolve through a mirror of Maven Central first

The `429` kept coming back after the 2026-12-02 and 2026-12-03 changes. From 2026-12-03 to 2026-12-16,
25 CI and Nightly jobs failed on `Too Many Requests` from Maven Central: 15 by 2026-12-07, one in the week
after, then 9 in a day, all on the first OIDC pull request, which lost a job to it in 6 of its 7 runs.
That pull request adds dependencies, and a pull request never writes the cache, so each Gradle job and
image build fetched them from Maven Central at once. The 30 seconds of retries did not outlast the
throttle, and signature checks still send requests from a warm cache.

So the fallback the Consequences name is taken. Every repository block of `app/settings.gradle.kts` and
`app/buildSrc/settings.gradle.kts`, plugins and dependencies alike, lists Google's public mirror of Maven
Central (`https://maven-central.storage-download.googleapis.com/maven2/`, repository `MavenCentralMirror`)
before `mavenCentral()`. Central stays as the fallback: the mirror answers `404` for a version it has not
copied yet, and Gradle then asks the next repository. The Plugin Portal routing of the 2026-12-04
amendment to [ADR-0115](0115-gradle-dependency-verification.md) is unchanged. Being in the settings
scripts, the mirror applies to every build: CI, the image builds, releases and local builds.
`DependencyVerificationGateTest` fails when a block loses it or lists it after Central.

- Good: CI resolves from storage that does not throttle GitHub's runner IPs, including the dependencies a
  pull request adds and the signature checks of a warm cache.
- Good: the mirror is no new trust boundary. Dependency verification
  ([ADR-0115](0115-gradle-dependency-verification.md)) checks every artifact and its signature against
  the committed metadata and keyring, whichever repository served it.
- Bad: the mirror trails Central. On 2026-12-16 a version published at 09:53 UTC the day before was
  copied by 01:54 UTC. A version newer than the last copy comes from Central, where a `429` can still
  fail it.
- Bad: an error from the mirror other than `404` (a `5xx`, a timeout) fails resolution; Gradle does
  not move on to Central after one. A mirror outage fails builds that Central alone would have served.
- Neutral: the alternatives were weighed. A proxy of our own (Artifactory, a Nexus) is the operated
  service the Consequences above rule out for the public repository. More caching cannot serve the
  dependencies a pull request adds, nor the signature checks of a warm cache. A regional third-party
  mirror trails Central the same way and offers less certain availability. Google's mirror is a full
  copy of Central behind Google Cloud Storage, which served a cold build's 3,031 downloads with no
  throttling. Verification makes the choice of host a question of availability, not of trust.
- Neutral: Gradle keeps module metadata per repository, so the first builds after this change resolve
  their metadata again, from the mirror.
