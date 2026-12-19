# Quality checks

What Homer tests automatically to keep its code clean, testable and tested,
where each check runs, and how to run it yourself. Homer is developed mostly by
coding agents. That makes every rule a machine can check a CI check, not a
review comment. The design and the rollout rules are in
[ADR-0081](adr/0081-crap-score-gate.md) (CRAP) and
[ADR-0082](adr/0082-quality-reports-report-first.md) (the gate). The current
mode of every check lives in
[`tools/quality/checks.json`](../tools/quality/checks.json).

## How the gate works

Every check writes the same three files into its own report directory:

- `<check>-summary.txt`, whose first line is the count, `findings=<n>`. The `crap` check writes `violations=<n>` instead, and the gate reads either;
- `<check>-report.txt`, which lists one `path:line message` per finding;
- `gl-code-quality-<check>.json`, a Code Climate-style list of the findings. The format is a GitLab-era leftover: GitHub renders no such file, so it only reaches the `quality-gate` artifact (below).

A check exits non-zero only on a real error, such as missing input or a tool
crash. Findings alone never fail it.

The CI job **`quality-gate`** reads every check listed in `checks.json`. It
prints a table with the top findings in the job's log, merges the Code Quality files into one
`code-quality.json`, and exits with one of three codes:

| Exit | Meaning | CI run |
| --- | --- | --- |
| 0 | no findings | passes |
| 3 | findings only in `warn` checks | passes; the job adds a warning annotation to the run |
| 1 | findings in a `required` check, or a report missing, broken or written for another threshold (a missing report of an `optional` check does not fail it; it shows as `not run`) | fails |

The job uploads the `quality-gate` artifact (7 days): the report directories under the root
`reports/quality/` and the merged `code-quality.json`. The console checks write under
`console/reports/quality/` and `crap` under `app/*/build/reports/crap` and `console/coverage/crap`;
those findings reach the artifact only merged into `code-quality.json`. GitHub shows no per-line coverage
annotations in a pull request's diff; the coverage reports only feed `diff-coverage` and `crap`.

A new check starts in `warn` mode, its findings get fixed, and then it is set
to `required`, which is one-way (ADR-0082). It can start as `required` straight away when the change that
adds it also fixes everything it finds, or when it budgets today's findings and ratchets the budgets down, as
`comment-policy` does. A required check never returns to
`warn`. Report-only Konsist rules live in their own lane (the
`architecture-backend-pending` check) until they reach zero, and then move into
the required suite. The lane is empty since the package-cycle rule became
required (ADR-0083), so the check is not listed until a rule enters it again.

## Diff mode: the checks of a change, for the edit loop

```bash
export JAVA_HOME=<path to a JDK 25>   # the backend checks run Gradle
node tools/quality/changed.mjs                       # every required check the change touches
node tools/quality/changed.mjs --only crap,detekt    # some checks; --only mutation-console / mutation-backend runs Stryker / PIT
node tools/quality/changed.mjs --base <rev>          # another base than the merge base with origin/main
```

The diff mode runs the checks against the change you are making: the working tree
against the merge base with `origin/main`, uncommitted and untracked files included
(ADR-0082). It runs a check only when the change touches what the check reads, and it
runs only the tests related to the change. It takes about ten seconds for a console
change and under a minute for a backend change. A full run takes as long as the whole
backend and console suites. It prints one table like the gate's, then each finding as
`path:line message`, and exits 0, 3 or 1 like `quality-gate`. Logs and tool output go to
`reports/quality/changed/`.

- **Tests and coverage.** On the backend, the tests for a changed Kotlin file are its
  own `<Name>*Test` classes in the mirrored test package. When it has none, they are the
  test classes that name one of its declarations. A changed test class runs as well, and
  a module with more than 40 related classes runs all its tests. The console runs
  `vitest related` on the changed files. A failing test or a compile error is a finding
  in the `build` row.
- **`crap` and `diff-coverage`** judge only the changed functions and lines, because the
  coverage comes from the related tests alone. A Kotlin file no test relates to is listed
  as *not measured*, and the pull request's full CI run decides it. A console file no test
  imports is a `diff-coverage` finding.
- **Every other check** reads the whole project and reports everything it finds. Main has
  no findings in a required check, so each finding comes from the change, even one in a
  file the change does not touch, such as an export left unused or a query that lost its
  index. Those are marked `(outside the change)`.
- **Not covered:** `app/buildSrc` is a build of its own (`app/gradlew -p app/buildSrc
  check`). The e2e and architecture modules' own code is not measured. Build-script-only
  changes run no backend check. `mutation-console` and `mutation-backend` run only when `--only`
  names them. `infra-lint` runs for a change to a shell script, a workflow, a Dockerfile or
  `.hadolint.yaml`, and reports an error when one of its four tools is not installed; a local tool
  of another version than CI's may find more or less. `comment-policy` runs for a change to a source file
  it lexes, to its budget file or to `CHANGELOG.md`. `decision-records` runs for a change to a source
  file `comment-policy` lexes, to `docs/workarounds.md`, to `SECURITY.md` or to a file a `Source` reads
  (the version catalog, `console/package.json`, `requirements.lock`, a Dockerfile or a workflow).
  `skipped-tests` reads CI's reports only, and `--only skipped-tests` is refused: a local run
  legitimately skips platform tests.

The diff mode is an approximation for the loop. The pull request's CI run still runs every
check in full.

### verify.mjs: the §5 table as one command

Root `CLAUDE.md` §5 maps a changed path to the command to run before committing, and
`tools/verify.mjs` is that table as a command:

```bash
export JAVA_HOME=<path to a JDK 25>   # the Gradle rows need it
node tools/verify.mjs                 # every row the change since origin/main selects
node tools/verify.mjs --dry-run       # print the plan without running it
```

It reads the same change as the diff mode — the working tree against the merge base with
`origin/main`, uncommitted and untracked files included — matches each changed path against
the row table, and runs each selected row's command once, in table order, printing the row
each command came from and stopping at the first non-zero exit. Two rows that share a
command (the backend verify row shares `app/**`'s) run it once. The row table lives in
`tools/verify.mjs` alone, so `CLAUDE.md` §5 and `CONTRIBUTING.md` keep no copy to drift
from. Each command is spawned as an argv array, never through a shell, so a changed path
that reads as an option or as shell text cannot alter it.

The rows are the §5 table: `app/**` and `app/buildSrc/**` (a separate Gradle build),
`console/**`, `clients/python/**` (its venv is in
[`clients/python/homer_langgraph/CLAUDE.md`](../clients/python/homer_langgraph/CLAUDE.md)),
`tools/quality/**` and `tools/verify.mjs` itself, a `*.sh` file, a workflow, a `Dockerfile`
or `.hadolint.yaml` (the `infra-lint` row, whose four tools must be on the `PATH`),
`site/**` and any tracked `*.md` or published file, the contract paths (`app/schemas/**`,
`app/AGENT.md`, `app/SERVER.md`, `Agent.kt`, `AppConfig.kt`) and the `.github/` community
templates. A change matching no row says so and exits 0 without running anything.

Like the diff mode, `verify.mjs` is an approximation for the loop; the pull request's CI
run is still the backstop (ADR-0084). It is a pre-commit helper, not a gate check: it has
no `checks.json` entry and writes no report (ADR-0082). A console change on a checkout
without `console/node_modules` makes `changed.mjs` and `verify.mjs` exit non-zero telling
you to run `npm ci` in `console/`, rather than failing deep inside a tool invocation.

The script sits at `tools/` rather than in `tools/quality/` on purpose, so the documented
command stays the shorter `node tools/verify.mjs`; its tests live beside the other quality
tools' (`tools/quality/verify.test.mjs`), and the quality row matches the script by name.
It reads the site row's published-file list from `site/scripts/sources.mjs` — a `tools/`
script importing into the site's module tree, so a rework of `sources.mjs` has a
`tools/verify.mjs` consumer to keep working.

## Checks in the gate

| Check | Mode | What it catches | Tool / source of the rule | Run locally |
| --- | --- | --- | --- | --- |
| `crap` | required | functions that are complex *and* under-tested: CRAP = cc² × (1 − cov)³ + cc over `crap.threshold` (8, the target) | Kotlin PSI + Kover; TypeScript compiler API + V8 coverage (ADR-0081) | `app/gradlew -p app crapReport`; `cd console && npm run test:coverage && npm run crap` |
| `kotlin-warnings` | required | any Kotlin compiler warning; compilation also fails on one (`allWarningsAsErrors`) | Kotlin compiler, CI Gradle log | any Gradle build |
| `architecture-backend` | required | documented backend conventions: tests mirror packages, every service and executor has a test, every `infra/` `*Parser`/`*Validator`/`*Builder` has a property-based test, executor naming, no inline 400 responses, `Route` builders in `routes/`, layering imports, no package cycles, DTO placement, `TelemetryService` interface, MockK only, raw reads of run-writable paths only through `FileOperations.readTextBounded` (allowlisted with a one-line reason per entry in the rule's test), **every secured `/api/v1` handler calls the `Authorizer`**, file / class / function-body / test-file line caps (the `MAX_*` constants of `SizeLimitsTest`, ratcheted: a cap more than 5% of itself (rounded up, at least 1) above the current maximum fails), function and constructor parameter caps (`MAX_FUNCTION_PARAMETERS`, `MAX_CONSTRUCTOR_PARAMETERS`, ratcheted like the line caps), no pass-through function (a body that only forwards its own parameters, unchanged and in order, to one call; exempt: overrides, operators, parameterless functions, interface members and a class function named like a member of an interface the class implements, a function with a parameter default, a forward whose callee or any receiver is a non-public (`private`, `protected` or `internal`) member of the same class or object, its companion or a parent class, or a private top-level member of the same file), backend budgets for `jscpd:ignore-start` and `@Tag(REPORT_ONLY)` (counts ratcheted like the size caps; `@Suppress` and comment rules are in `comment-policy`), full layer order (HTTP → Services → Execution → Executors → Infra, ADR-0083) | Konsist module `app/architecture` | `app/gradlew -p app :architecture:test` |
| `eslint-warnings` | required | ESLint warnings, including cognitive complexity (`sonarjs/cognitive-complexity`) and nesting depth (`max-depth`) per function, each capped at the worst function today, and parameters per function (`max-params`) and props per component (`homer/max-props`), capped at today's worst by `MAX_PARAMS` / `MAX_PROPS` in `console/eslint.config.mjs`; and console architecture rules: backend calls only through `homerApi`, no native `EventSource`, `CONSOLE_*` env read only in layout/middleware, `queryKeys` registry, SSE never writes cache, no body font, lucide icons only, `dark:` only with a stated reason | ESLint, rules from `console/CLAUDE.md` | `cd console && npm run lint` |
| `architecture-console` | required | layering (`lib` ↛ `components`/`app`, `components` ↛ `app`, `components/ui` is a leaf, `types/homer.ts` imports nothing), no circular imports | dependency-cruiser | `cd console && npm run quality:report` |
| `unused-console` | required | unused files, exports and dependencies | knip | `cd console && npm run quality:report` |
| `size-console` | required | console files over `MAX_FILE_LINES` and functions over `MAX_FUNCTION_LINES` (`console/scripts/size.mjs`), a cap more than 5% of itself (rounded up, at least 1) above the current maximum (ratchet; also for the `MAX_PARAMS` / `MAX_PROPS` lint caps, measured by a probe run over the files they cover), and the console `jscpd:ignore-start` budget (`JSCPD_IGNORE_BUDGET`, ratcheted the same way) | ESLint `max-lines*`, a separate run | `cd console && npm run quality:report` |
| `dto-contract` | required | drift between backend DTOs and their hand-written mirrors in `console/types/homer.ts`: missing or extra fields, nullability, coarse types, enum values, sealed variants. The mirrors cover every wire type the console reads — REST bodies, request bodies, the error body and the `data:` payload of each SSE frame — and `DtoContractRootsTest` fails a `@Serializable` body a route responds with that is neither a root nor a listed exemption. A TS declaration is matched to the Kotlin class of its simple name or its `RENAMES` entry; each needs a Kotlin counterpart or a `CONSOLE_ONLY` reason, and every exported Kotlin class must be mirrored, so neither side drops out silently. The backend encodes with `encodeDefaults` and explicit nulls, so a response carries every field and only a Kotlin-nullable field the TS type does not allow `null` for matters; a request is the other way round: TS must not leave out, or send `null` for, a field Kotlin requires | `DtoContractTest` (kotlinx.serialization descriptors) + TypeScript compiler API | `app/gradlew -p app :app:test`, `cd console && npm run quality:dto-types`, `node tools/quality/dto-contract.mjs` |
| `diff-coverage` | required | a pull request's added or changed lines are less than 80% covered in a file | Kover XML + V8 coverage vs `git diff` | `node tools/quality/diff-coverage.mjs origin/main` (after coverage runs) |
| `koverVerify` (Gradle task, run by `check koverVerify` in CI) | required | a backend module's line coverage under its floor: `koverMinLine` in the module's `gradle.properties` (`app` 97, `homer-runner` 93, `agentdebug` 90, `runner-protocol` 89), one point under the measured coverage rounded down (98.05, 94.4, 91.7 on 2026-11-20; 90.7 for `runner-protocol` on 2026-12-06), so a normal PR has headroom: `diff-coverage` asks only 80% of changed lines. Raised by hand as coverage grows, never lowered (ADR-0082). A module without the property (no tests) has no rule | Kover (`kotlin-jvm.gradle.kts`) | `app/gradlew -p app koverVerify` |
| `duplication` | required | copy-pasted blocks in production code of both stacks; import and package lines are not counted. Repetition a contract fixes (a `@Serializable` variant restating its base's fields, an interface override's signature) may be wrapped in `// jscpd:ignore-start` … `// jscpd:ignore-end` with a one-line reason above it, in backend production code and within `JSCPD_IGNORE_BUDGET` (the console's budget is 0, in `size-console`) | jscpd | `node tools/quality/duplication.mjs` |
| `duplication-tests` | warn | copy-pasted blocks of 30 lines or more in the tests of both stacks (`src/test/**/*.kt`, `*.test.ts`, `*.test.tsx`); import and package lines are not counted | jscpd | `cd tools/quality && npm ci`, then `node tools/quality/duplication.mjs tests` |
| `detekt` | required | defects in code bodies that Konsist reads only as text: coroutine misuse (`GlobalScope`, a swallowed `CancellationException`, a suspending cleanup in `finally` outside `NonCancellable`, `Thread.sleep` in `suspend`), exception handling (a swallowed cause, a too generic throw), likely bugs (`!!`, `exitProcess` outside `main`), dead code (an unused parameter, variable, or private class, function or property), a file not named after its single top-level declaration (`MatchingDeclarationName`), cognitive complexity and nesting depth per function (above the caps set at the worst function today, GH #307, GH #308). Only the coroutines, exceptions and potential-bugs rule sets, the unused-code rules of the style set, that one naming rule and the complexity set's `CognitiveComplexMethod` and `NestedBlockDepth`; size and the rest of naming and style are other checks' job | detekt 2.0 (alpha, K2 Analysis API) with type resolution, `app/config/detekt/detekt.yml`. detekt does not run the kotlinx.serialization compiler plugin, so it logs the generated `serializer()` calls as unresolved; a rule reading those expressions can miss a finding there | `app/gradlew -p app detektMain -Dorg.gradle.jvmargs="-XX:MaxMetaspaceSize=1g"`, then `node tools/quality/detekt.mjs` |
| `query-plans` | required | a full scan (`SCAN` without an index) of a table that grows with use (the list in SQLite rule 1, `app/CLAUDE.md`) in any SQL statement production code runs during `:app:test`. An unfiltered primary-key page (`ORDER BY id LIMIT n`) is no finding; a statement the planner cannot prepare is one, and an empty capture fails the report. A query no test runs is not checked | `QueryPlanCapture` (a test-only Exposed `GlobalStatementInterceptor`) records each statement and its source line; `QueryPlanReport` plans them with `EXPLAIN QUERY PLAN` on a freshly migrated schema without `sqlite_stat1` | `app/gradlew -p app :app:queryPlanReport`, then `node tools/quality/query-plans.mjs` |
| `query-repeats` | required | a statement production code runs three or more times in one transaction during `:app:test`: a query or write per row in a loop (SQLite rule 2). A read is major, a write minor; a JDBC batch counts once. Deliberate repeats are listed with their reason in `tools/quality/query-repeats.mjs` | the same `QueryPlanCapture`, counting statements per transaction | `app/gradlew -p app :app:queryPlanReport`, then `node tools/quality/query-repeats.mjs` |
| `infra-lint` | required | defects in the code the stacks' own checks do not read: every tracked shell script (`*.sh`, the helpers shipped into agent workspaces among them; the generated `app/gradlew` is not one), the GitHub workflows (template injection, credentials a checkout persists, caches a release reads, unpinned actions, expression and type errors, and ShellCheck over each `run:` block) and every tracked Dockerfile. zizmor runs `--offline`, so no finding depends on the network. An exception is an inline `# shellcheck disable=SC…`, `# zizmor: ignore[…]` or `# hadolint ignore=…` with its reason beside it; a hadolint rule that holds for the whole repository is ignored in `.hadolint.yaml`, with its reason | shellcheck 0.11.0, actionlint 1.7.12, zizmor 1.32.0, hadolint 2.15.1, release binaries that job `homer-infra-lint` pins by version and SHA-256 | `node tools/quality/infra-lint.mjs` with the four tools on the `PATH` (e.g. `brew install shellcheck actionlint zizmor hadolint`) |
| `comment-policy` | required | comments that are neither a contract nor a load-bearing constraint (ADR-0117), in every file git tracks or does not ignore (untracked new files too, so the diff mode sees them) that is written in a language it reads: Kotlin, TypeScript and JavaScript, Python, shell, Dockerfiles, YAML, TOML, CSS, the `<script>` and `<style>` blocks of a Vue component, and the `#`-line formats `.properties`, `.editorconfig`, env files (`.env.example`, `*.env`), pip inputs (`requirements*.in`), `.gitignore`, `.dockerignore`, `.gitattributes` and `CODEOWNERS`. Rules: a comment block over 2 content lines, or a KDoc, JSDoc or docstring over 3 (`length`; delimiter-only and blank lines, and suppression directives, do not count); a citation other than `ADR-NNNN`, `CWE-NNN`, `W-NNN` or `AR-NN`, such as a URL, an issue number or key, or a review round (`citation`); a shortcut word (`workaround`, `temporary`, `legacy`, `deviates`, `until` followed by a release word such as `until X ships` or `until X is fixed`, and the rest of the list in the check) in a block that cites no `ADR-NNNN`, `W-NNN` or `AR-NN` and holds no `removeIn x.y.z` marker (`shortcut-word`); an upper-case `TODO`, `FIXME` or `XXX` (`todo`); past-implementation narration (`narration`); each suppression — `@Suppress`, `eslint-disable`, `@ts-expect-error`, `@ts-ignore`, `# noqa`, `# type: ignore`, `shellcheck disable`, `hadolint ignore`, `zizmor: ignore` — counted (`suppression`), and one without a reason on its line, inside it or in a comment-only line directly above (`suppression-reason`); a `removeIn x.y.z` comment marker (`// removeIn x.y.z`, `# removeIn x.y.z`, or `@removeIn x.y.z` in JSDoc) that the newest released version in `CHANGELOG.md` has reached (`remove-in`). Every rule is counted per area (`backend-main`, `backend-test`, `console`, `python`, `infra`, `tools`) against its budget in `tools/quality/comment-policy-budgets.json`, seeded at the counts of 2026-11-19 and ratcheted like the size caps: a count over its budget lists each occurrence; a budget more than 5% of itself (rounded up, at least 1) above its count is a finding naming the value to lower it to. Not read, each named with its reason in the check's `EXCLUDED` list (a test fails on a repository file that is neither read nor named there): installed dependencies (`node_modules/`); build output (`build/`, `dist/`, `.next/`, `coverage/`); the generated copies under `plugins/homer-authoring/`; the captured CLI output streams under `app/app/src/test/resources/claude/` and `llm/`; the Gradle wrapper (`gradle-wrapper.properties`, `gradlew`, `gradlew.bat`); generated dependency pins (`*.lock`, `tools/pip-audit/requirements.txt`); Gradle dependency-verification files (`verification-metadata.xml`, `verification-keyring.keys`); license texts (`LICENSE`, `NOTICE`); service registrations (`META-INF/services/`); Markdown, HTML, XML, Mermaid and text, which have no lexer; JSON and JSON Lines, which have no comment syntax; images and binaries; and the e2e fixture symlinks `app/e2e/fixtures/agents/file-links/inside-link` and `outside-link`. Hand-written test fixtures are read | small per-language lexers in `tools/quality/comment-lexers.mjs` (strings, template literals, regex literals, heredocs, command substitutions and YAML quoting skipped; JSX text is not lexed) | `node tools/quality/comment-policy.mjs`; `node tools/quality/comment-policy.mjs --counts` prints the counts per rule and area |
| `decision-records` | required | records of shortcuts that do not hold (ADR-0117). The workaround registry [`docs/workarounds.md`](workarounds.md): a row whose `ID` is no unique `W-NNN`, or with an empty column; a `Source` (`gradle:<key>` in `[versions]` of `app/gradle/libs.versions.toml` (a rich version by its `strictly`, else its `require`), `npm:<package>` in `console/package.json` with a leading `^` or `~` dropped (any other range is no version), `pip:<package>` in `clients/python/requirements.lock`, `image:<name>` from the `FROM <name>:<tag>@sha256:` lines of `Dockerfile`, `Dockerfile.*` and `*.Dockerfile` (`image:<name>@<stage>` only the line ending `AS <stage>`), `ci:<ENV_NAME>` from the `.github/workflows/` env values) that resolves to no single version, or to another version than the row's `Version`, so an upgrade re-checks the exit condition and updates the row or removes the workaround; a `Where` file that does not exist or does not name the row's id. `SECURITY.md`: an accepted-risks row without a unique `AR-NN` id in its first column. In both tables, a missing `|---|` separator row, a row of another width than the header, or a blank or other line that interrupts the table before its last row (Markdown would end the table there) is a finding, and the rows after it are still checked. Every source `comment-policy` reads: a `W-NNN` or `AR-NN` cited in a comment with no row (strings and code are not read) | the comment lexers of `comment-policy` | `node tools/quality/decision-records.mjs` |
| `skipped-tests` | required | a test the CI run skipped: a JUnit `<testcase>` holding `<skipped>` (a `@Disabled` test, a failed `Assumptions` call), a Vitest `skip` or `todo`, a pytest `skip`, `skipif` or `xfail` (ADR-0117). It reads the JUnit XML of `:app`, `:architecture`, `:homer-runner`, `:agentdebug` and `buildSrc` (`homer-app-tests`; `:runner-protocol`'s results are not packed yet, since `ci.yml` names the paths explicitly — [ADR-0119](adr/0119-runner-protocol-module.md)), of `:e2e` (`homer-e2e`, which runs it against a live stack; `homer-app-tests` runs it without one, where it skips by design, and does not pack that report), Vitest's JUnit report (`homer-console-tests`, `console/reports/quality/junit/vitest.xml`) and pytest's (`homer-python-tests`, Python 3.14 leg, `clients/python/report.xml`). A skipped testcase counts once; a suite's `skipped` count adds only the skips none of its testcases names. A stack whose report is missing or holds no test is a finding, so the check never passes on no input. CI only: the diff mode never runs it, since a local run legitimately skips platform tests (macOS has no `setsid` or `/proc`) | JUnit XML reports | `app/gradlew -p app test` and `app/gradlew -p app/buildSrc test`; `cd console && npm run test:coverage -- --reporter=default --reporter=junit --outputFile.junit=reports/quality/junit/vitest.xml`; `cd clients/python && .venv/bin/python -m pytest --junitxml=report.xml`; then `node tools/quality/skipped-tests.mjs` (on macOS it lists the platform skips) |
| `mock-calls` | warn | a `:app` test in which one mock method was called 1,000 times or more: a stub answering a timed wait at once inside a polling loop (`CLAUDE.md` §6). From 20,000 calls the test itself fails. Every test's recorded mock calls are cleared after it, so they no longer pile up in the test JVM | `MockCallBudget`, a JUnit extension the `:app` test task autodetects | `app/gradlew -p app :app:test`, then `node tools/quality/mock-calls.mjs` |
| `doc-companions` | warn | a pull request that changes a file without the changelog or canonical doc that goes with it (root `CLAUDE.md` §6, §8–§10). The one list of these rules is [`tools/quality/doc-companions.json`](../tools/quality/doc-companions.json): each rule names `paths` (minus `except`) and the `companions` the same pull request should also change, one finding per rule naming the companions it leaves out. A deleted file counts as changed, as a source and as a companion. A rule's `label` on the pull request silences that rule alone: `no-changelog` for the changelog rule. The labels are read from the pull-request event, so one added after the last push counts from the next push. A push to `main` has no base: the check reports itself skipped. The diff mode never runs it | `git diff --name-only` of the merge commit's first parent | `PR_LABELS='[]' node tools/quality/doc-companions.mjs origin/main` |
| `mutation-console` | warn, optional (its job runs only on pull requests; a missing report does not fail the gate) | surviving mutants on the console lines a pull request changes, i.e. tests that run code without asserting it. `--changed` mutates only the changed lines (whole files would scale a run with every touched file's size), and both modes ignore static mutants, each of which reruns the whole suite. Accepted exceptions (`tools/quality/mutation-exceptions/console.json`, key → reason; the key includes the mutated line's text, no line number, so an entry covers only that exact line's mutants of that kind and editing the line makes it stale) leave the score and the findings, counted as `accepted` and listed in `mutation-console-accepted.txt`; a full run reports a stale entry (one matching no survived or uncovered mutant) as a finding, a pull request's run does not | Stryker (Vitest runner) | `cd console && MUTATE_BASE=origin/main npm run mutation:changed` |
| `mutation-backend` | warn, optional (job `homer-app-mutation`, pull requests only) | surviving or uncovered mutants on the `:app` code lines a pull request changes (other modules are not mutated). PIT mutates each changed class whole and runs every `:app` test (package `homer.app.*`) that covers a mutant; mutants that only remove a call the Kotlin compiler adds are ignored, and so are `replaced return value with null` mutants on a function or lambda that returns Unit, since nothing reads that value: the mutated method's JVM descriptor decides, and for a suspend function, whose state machine always returns `Object`, its source declaration does — a suspend lambda's `invokeSuspend` carries neither signal, so its null-return mutants stay scored. A change to comments only runs no PIT. The PIT run has a time budget, `MUTATE_BUDGET_SEC` (default 14 minutes, inside the job's 20): a run over it is stopped and the check reports itself skipped, leaving those classes to the weekly full run. Accepted exceptions (`tools/quality/mutation-exceptions/backend.json`, key → reason, no line numbers) leave the score and the findings, counted as `accepted` and listed in `mutation-backend-accepted.txt`; the key includes the mutant's line text, so an entry covers only that exact line's mutants of that kind and editing the line makes it stale. A key ending in `<inline>` (a mutant in code the Kotlin compiler inlined, past the file's end, or one whose source file the checkout cannot read) matches every such mutant of its description in the method, so its entry is `{ "reason": "…", "count": N }`, the number of mutants it accepts. Console keys are `<file>#<mutator>#<original text>→<replacement>#<line text>` and backend keys `<PIT source path>#<mutated method>#<description>#<line text>`, text trimmed and whitespace runs collapsed. The weekly full run reports a stale entry (one matching no survived or uncovered mutant) and an `<inline>` entry matching another number of mutants than its `count` (those still accepted) as findings, a pull request's run does not | PIT (`tools/quality/pit-changed.mjs`) | `MUTATE_BASE=origin/main node tools/quality/pit-changed.mjs` |

Fixing a `crap` finding in the console: V8 counts JSX inside `cond && <X/>` as
covered even when it never renders. After moving such a block into its own
component, re-measure before you trust the score; it may need real tests.

Run any `tools/quality` script from the repository root after
`cd tools/quality && npm ci` once. `node tools/quality/gate.mjs` prints the same
table CI does, once the reports exist.

## Other automated checks

| What | Where | Run locally |
| --- | --- | --- |
| Backend unit and integration tests (JUnit, MockK, Ktor test host); Kover coverage. `:app:test` runs in parallel forks (half the cores); the capture files behind `query-plans`, `query-repeats` and `mock-calls` are written per worker and merged by their readers | `homer-app-tests` | `app/gradlew -p app :app:test` |
| ktlint formatting and lint | `homer-app-tests` (`check`) | `app/gradlew -p app ktlintFormat` |
| Contract backstops: `ModelSchemaContractTest` (config and agent models vs. schemas: property names and required sets), `SchemaDocTableContractTest` (schemas vs. the `SERVER.md` / `AGENT.md` field tables: rows, required flags, defaults), `SchemaValidationTest` (schemas vs. example config and agents), `AgentMdExamplesTest` / `ServerMdExamplesTest` (every complete `AGENT.md` / `SERVER.md` example parses and validates), `AuthoringPluginBundleTest` (bundled plugin copies are byte-identical), `FiniteLimitsContractTest` (a config or agent property named `max*`, `*Limit*`, `*Timeout*`, `*Ttl*` or `concurrency` is non-nullable with a default (`*Limit*`, `*Timeout*` and `*Ttl*` match a camel-case segment, any case); a shrink-only exemption map holds today's violations), `ConstraintsNameTheirTestsTest` (every `Constraint:` bullet in the backend `CLAUDE.md` guides ends with `Enforced by` and a test that exists in `:app`, `:architecture`, `:homer-runner`, `:runner-protocol` or `agentdebug`) | `homer-app-tests` | `app/gradlew -p app :app:test` |
| Third-party notices and license policy (backend and console) | `homer-app-tests`, `homer-console-tests` | `app/gradlew -p app :app:checkThirdPartyNotices`; `cd console && npm run licenses:check` |
| buildSrc's own tests (`CrapScoreTest`, `ThirdPartyNoticesTest`, `QualityConfigTest`) | `homer-app-tests` | `app/gradlew -p app/buildSrc check` |
| Console tests (Vitest, React Testing Library, jsdom), with V8 coverage | `homer-console-tests` | `cd console && npm test` / `npm run test:coverage` |
| Console type check and production build | `homer-console-tests` | `cd console && npm run build` |
| High+ advisories in shipped console dependencies | `homer-console-tests` | `cd console && npm audit --omit=dev --audit-level=high` |
| Known advisories in the LangGraph Python runtime's dependencies (`pip-audit`, PyPI advisory data): `clients/python/requirements.lock`, the hash-pinned tree the image installs ([ADR-0114](adr/0114-python-runtime-installs-from-a-hash-pinned-lock.md)), any severity (the data carries none); the test extra is not audited. pip-audit installs from hash-pinned `tools/pip-audit/requirements.txt` | `homer-python-tests`, Python 3.14 leg | `pip install --require-hashes --no-deps -r tools/pip-audit/requirements.txt` into a venv, then `cd clients/python && pip-audit --strict --require-hashes --disable-pip -r requirements.lock` |
| Secrets in the commits a pull request adds, merge commits included: each is scanned against every parent, so a secret added while resolving a conflict is found. gitleaks 8.30.1, the release binary pinned by version and SHA-256 (`tools/pr-policy/gitleaks.env`); not gitleaks-action, which needs a license key for an organization's repositories, nor trufflehog, whose verification sends candidate secrets to the providers' APIs. The rules are the defaults plus the placeholder allowlist in `.gitleaks.toml`, one entry per file, rule and exact value with its reason. The script, the pinned release and `.gitleaks.toml` are read from the pull request's base, and the pull request's own `.gitleaksignore` and `gitleaks:allow` comments are ignored, so a pull request cannot allowlist its own secret: an allowlist entry for a new fixture merges before the fixture, in a pull request of its own. Findings are logged redacted. `tools/pr-policy/secret-scan-test.sh` (job `pr-policy-tests`) proves the merge-commit case, the base-only rules, that a curl placeholder entry covers its own file and no other, the fail-closed check of an unresolvable range, and that the installer refuses an archive whose SHA-256 differs from the pin | `secret-scan` (PR policy workflow) | `tools/pr-policy/secret-scan.sh "$(tools/pr-policy/install-gitleaks.sh /tmp/gitleaks)" origin/main HEAD` |
| `tools/quality` script tests | `quality-gate`, before the scripts run | `cd tools/quality && npm test` |
| Release-page notes script tests (`tools/release/notes.sh`: changelog section, verified image digests) | `release-notes-tests` | `tools/release/notes-test.sh` |
| Gradle seed script tests (`tools/ci/gradle-home.sh`, against a stub `docker`: the seed reaches the build only when given, and no lock file survives) | `release-notes-tests` | `tools/ci/gradle-home-test.sh` |
| Cache prune script tests (`tools/ci/cache-prune.sh`, against a stub `gh`: it deletes only idle superseded entries of the listed families on `main` and the caches of closed pull requests, never a Gradle dependency entry or a family's newest) | `release-notes-tests` | `tools/ci/cache-prune-test.sh` |
| Merge rules on `main`, tracked in [`.github/rulesets/`](../.github/rulesets/) ([ADR-0084](adr/0084-github-actions-ci-on-hosted-runners.md)): every required check from GitHub Actions is a job a pull request runs, under that exact name and not a matrix job; every other required status is one the test names; the code scanning tool the ruleset waits for runs on pull requests | `homer-app-tests` | `app/gradlew -p app :app:test --tests 'homer.app.RulesetGateTest'` |
| Documentation site: generator tests, an ADR status guard (every ADR's status is one the ADR README defines, no ADR that tracked code, a workflow or a `CLAUDE.md` cites is still `proposed` or has no parsable status, the ADR index shows each ADR's front-matter status, links the file its number names and covers every ADR file, each ADR's `# ADR-NNNN` heading carries its filename's number, the numbering has no hole, and an ADR amended in place dates that amendment in front matter — an ascending `amended:` list covering every amendment the ADR carries, and a `superseded-by:` naming existing ADRs, and no italic amendment note such as `*(Amended …)*` or `*Superseded …*`: an amendment is a README-form section or blockquote), a check that site heading ids match GitHub's (duplicates numbered alike), and a build that fails on a link to a file the repository does not hold, a dead link between pages, or a link whose `#fragment` names no id on the page it points at (ADR-0087). Every tracked `*.md` file outside `site/pages/` (whose links name site routes, which the build's own dead-link check covers), published or not, is link-checked too (`site/scripts/md-links.mjs`): each relative link must name an existing file or directory and each `#anchor` a heading (GitHub's slug, case-sensitive) or `<a id>`, ignoring code blocks and spans; in the `CLAUDE.md` guides a backticked repository path must exist as well | `docs-site` | `cd site && npm ci && npm test && npm run docs:build` |
| Forbidden synonyms (required): a word the glossary lists as a synonym of a term (the retired word for an agent) in the tracked `*.md` files (not ADRs, the CHANGELOG or the archival `docs/` files), the feature atlas, backend `src/main` identifiers or console production identifiers fails with `file:line` and the term to use; allowed contexts, each with its reason, live in the glossary's tables, and an allowance that excuses nothing fails too (`site/scripts/glossary-synonyms.test.mjs`) | `docs-site` (part of `site`'s `npm test`) | `cd site && npm ci && npm test` |
| CLAUDE.md size budget (required): every tracked `CLAUDE.md` has a cap in UTF-8 bytes (`site/scripts/claude-md-budget.mjs`; the root, app and console guides load in every session, the nested ones when working in their subsystem), and a guide over its cap, a cap more than 5% of itself (rounded up, at least 1) above the current size (ratchet), a tracked guide with no cap or a cap for an untracked file fails naming the file and the fix (`site/scripts/claude-md-budget.test.mjs`) | `docs-site` (part of `site`'s `npm test`) | `cd site && npm ci && npm test` |
| CHANGELOG `[Unreleased]` format (required): every bullet of the `[Unreleased]` section of `/CHANGELOG.md` (released sections are grandfathered) sits under a `### Homer` or `### Console` subsection, carries the §8 form `- **<Category>: <title>** — <one sentence>.` with a Keep-a-Changelog category or `BREAKING`, is at most 300 characters and one sentence, and links only to `docs/adr/…`; entries are checked as the site renders them — a bullet wrapped over source lines is one entry (a blank-line-separated indented paragraph included), and lines a fence or comment hides are skipped — and each failure names the entry's line. The 300 cap is the accepted ticket's decision, counting characters rather than bytes, with released history left as is instead of enforcing the cap there too (`site/scripts/changelog-format.test.mjs`) | `docs-site` (part of `site`'s `npm test`) | `cd site && npm ci && npm test` |
| LangGraph Python runtime tests, on Python 3.12 (the package floor) and 3.14 (the images' interpreter) | `homer-python-tests` (both legs) | `cd clients/python && .venv/bin/python -m pytest` |
| Python lint: `ruff check` over `clients/python` with ruff's defaults plus `B` (bugbear), `BLE` (blind except), `S` (bandit) and `PLR0913` (too many arguments, at most 5 parameters at ruff's default; tests exempt, `homer_fanout` exempted inline as public API), configured in `clients/python/pyproject.toml`; any finding fails the job | `homer-python-tests` (both legs) | `cd clients/python && .venv/bin/ruff check` |
| Black-box E2E suite against the production backend image (also proves `app/Dockerfile` builds) | `homer-e2e` | see [`app/e2e/README.md`](../app/e2e/README.md) |
| Console browser smoke (Playwright, Chromium): the production build from the checkout against the E2E stack's backend; bearer sign-in, the process list and a process's detail page, the nonced `Content-Security-Policy` with no violation, one runtime plugin route, and SSO sign-in through a mock OIDC IdP against a second backend (compose profile `sso-smoke`), including the not-allowed message for a user outside the access group. Not a required check of the `main` ruleset | `homer-console-smoke` | see [`console/TESTING.md`](../console/TESTING.md#browser-smoke) |
| Known CVEs in backend dependencies (OWASP dependency-check, NVD data from the dependency-check project's daily mirror) | `dependency-check` (Nightly workflow): daily, or run by hand with `workflow_dispatch` | `app/gradlew -p app :app:dependencyCheckAnalyze :homer-runner:dependencyCheckAnalyze` |
| Known vulnerabilities in the images a release publishes (grype 0.121.3, pinned by version and SHA-256): `homer-app`, `homer-runner` and `homer-console`, built from the checkout for linux/amd64, covering OS packages, the JRE, the jars, the Python tree and the global npm tree. A High or Critical finding with a fixed version fails the scan, unless a rule in `.grype.yaml` accepts it with the `SECURITY.md` row it cites (`tools/quality/grype-ignore.test.mjs` fails a rule that names no advisory, cites no row, or leaves the package's name, version, type or location open); the job is report-first (`continue-on-error`) until the three images are clean ([ADR-0113](adr/0113-nightly-image-scan-with-grype.md), backlog below). The job summary counts every finding per severity and lists the High and Critical ones; the grype JSON reports are the `image-scan` artifact. A failed scan opens an issue titled "Nightly image scan is failing", or comments on it when one is open (`image-scan-alert`) | `image-scan` (Nightly workflow): daily, or run by hand with `workflow_dispatch` | `docker build -f app/Dockerfile --target runner -t homer-app:scan .`, then `grype docker:homer-app:scan` from the repository root, where grype reads `.grype.yaml` (likewise `--target homer-runner`, and `console/Dockerfile` with context `console`) |
| Console image must not ship LGPL-3.0 `libvips` | `image-builds` job of the Release workflow (tags, and `workflow_dispatch` builds of a protected branch) | — |
| Full backend mutation run (PIT, every class of `:app`), sharded per package so each shard fits the 6-hour job limit (`tools/quality/pit-full.mjs`); score and undetected (survived or uncovered) mutants of all shards in one job summary, marked `partial` (and no stale exception judged) when a shard of the checkout has no report | `backend-mutation-shards`, `backend-mutation` (one job per package) and `backend-mutation-report` (Nightly workflow): weekly, or run by hand with `workflow_dispatch` and `full-backend-mutation` | `node tools/quality/pit-full.mjs run homer.app.infra` (one package; `shards` lists them), then `node tools/quality/pit-full.mjs merge reports/quality/mutation-backend-shards` (a full run only with every package's report there; else `partial`, naming the missing ones; a report of no package of the checkout is refused) |
| Full console mutation run (~7,500 mutants); score and undetected (survived or uncovered) mutants in the run's job summary | `console-mutation-full` (Nightly workflow): weekly, or run by hand with `workflow_dispatch` and `full-console-mutation` | `cd console && npm run mutation` |

## Conventions the checks back up

- **Tests (root `CLAUDE.md` §6).** Every new public function, route, service
  or executor has a test, and so does every console component, hook and
  utility. User-visible backend changes also get E2E coverage. Parsers,
  validators, formatters and security-relevant input handling also get a
  property-based test (`kotest-property`, `fast-check`).
- **New code is written to the target.** CRAP ≤ 8
  per function, no new warning, no new finding in any `warn` check in code you
  touch.
- **Security by design (root `CLAUDE.md` §12).** Denial-path tests for every
  gate. Every secured handler's explicit `Authorizer` call is enforced by the
  required route rule.
- **AI review of GitHub pull requests ([ADR-0091](adr/0091-ai-review-of-github-pull-requests.md)).**
  The `main` ruleset requires the `homer-ai-review` status, which is `success`
  when no blocker or major finding is open.
  - A pull request from an organization member is reviewed 30 minutes after
    its last push.
  - One from anyone else is reviewed once a maintainer has approved its head
    commit, and only after a pre-check. When such a pull request changes a
    build, test or CI file, or `CLAUDE.md`, the pre-check stops the AI review
    and a maintainer reviews the pull request by hand.
  - After fixing the findings, an organization member asks for the next round
    with an `@homer review` comment. The review answers in its threads and
    resolves the ones a later round finds fixed.

## Open backlog and next steps

The rows below are a hand-maintained backlog snapshot, not a live status — the
newest of them dates from 2026-11-14, when the nightly image scan joined it. For
the current numbers, look at the `quality-gate` job's table and its report
artifacts.

| Item | State | Next step |
| --- | --- | --- |
| `crap.threshold` | 8 (the target), required | keep it: new and changed functions stay at CRAP ≤ 8 (in practice cc ≤ 7) |
| `mutation-console` | per pull request; weekly full run | raise test strength on the weekly run's survivors |
| detekt 2.0 stable | `detekt` runs on 2.0.0-alpha.6 | move to 2.0 stable once it ships |
| `mutation-backend` | per pull request; weekly full run of `:app`, sharded per package | raise test strength on the weekly run's survivors; decide on the numbers whether a check turns required |
| `image-scan` | report-first (`continue-on-error`); at introduction (2026-11-14) every image had High or Critical findings with a fix: the base images' OpenSSL, zlib, musl and Node.js, npm's own dependency tree (Alpine's `npm` package in `homer-app`, the one in the console's base image), the Go modules in Alpine's `glab` and `git-lfs`, and older `langgraph-checkpoint*` releases the Alpine `pip install` resolves. Since 2026-11-21 none is left: the server images run Alpine 3.24, zlib and OpenSSL, and since 2026-12-03 BusyBox, are upgraded at build time (W-022, W-023), npm is pinned in `homer-app` and dropped from the console, Guava is held above the flagged release (W-024), and the Go modules in Alpine's `glab` (AR-16), since 2026-12-03 the `tar` npm bundles (AR-19) and since 2026-12-17 the Go toolchain and `golang.org/x/net` in Alpine's `glab` and `git-lfs` (AR-21) are accepted in `.grype.yaml` | drop `continue-on-error` once a nightly run on `main` passes, so a finding fails the run |
