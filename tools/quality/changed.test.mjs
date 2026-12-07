import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import {
  changedLinesOf,
  consoleBuild,
  results,
  asPaths,
  buildFailures,
  consoleErrors,
  declaredNames,
  formatFindings,
  fromCodeQuality,
  gradleTasks,
  kotlinFile,
  parseArgs,
  relatedTests,
  reportStep,
  requireConsoleModules,
  scope,
  selectChecks,
} from './changed.mjs';
import { writeCheck } from './lib.mjs';

const CHECKS = [
  'crap',
  'kotlin-warnings',
  'architecture-backend',
  'eslint-warnings',
  'architecture-console',
  'unused-console',
  'duplication',
  'diff-coverage',
  'size-console',
  'dto-contract',
  'detekt',
  'query-plans',
  'query-repeats',
  'infra-lint',
  'comment-policy',
  'decision-records',
  'skipped-tests',
].map((name) => ({ name, mode: 'required' }));
const ALL = [...CHECKS, { name: 'mutation-console', mode: 'warn' }, { name: 'mutation-backend', mode: 'warn' }];
const SRC = 'app/app/src/main/kotlin/homer/app';
const TEST = 'app/app/src/test/kotlin/homer/app';

test('parseArgs reads --base and --only and rejects anything else', () => {
  assert.deepEqual(parseArgs(['--base', 'abc', '--only', 'crap,detekt']), { base: 'abc', only: ['crap', 'detekt'] });
  assert.deepEqual(parseArgs([]), { base: undefined, only: undefined });
  assert.throws(() => parseArgs(['--base']), /--base needs a value/);
  assert.throws(() => parseArgs(['--fast']), /unknown argument --fast/);
});

test('a console-only change selects the console checks and the shared ones', () => {
  assert.deepEqual(
    [...selectChecks(['console/lib/a.ts'], ALL)].sort(),
    ['architecture-console', 'comment-policy', 'crap', 'decision-records', 'diff-coverage', 'duplication', 'eslint-warnings', 'size-console', 'unused-console'],
  );
});

test('a backend change selects the backend checks, dto-contract only for main sources', () => {
  const backend = ['architecture-backend', 'comment-policy', 'crap', 'decision-records', 'detekt', 'diff-coverage', 'duplication', 'kotlin-warnings', 'query-plans', 'query-repeats'];
  assert.deepEqual([...selectChecks([`${TEST}/ATest.kt`], ALL)].sort(), backend);
  assert.deepEqual([...selectChecks([`${SRC}/A.kt`], ALL)].sort(), [...backend, 'dto-contract'].sort());
  assert.ok(selectChecks(['console/types/homer.ts'], ALL).has('dto-contract'));
});

test('docs select nothing; build scripts, buildSrc and tooling select comment-policy and decision-records alone', () => {
  assert.equal(selectChecks(['docs/x.md', 'console/README.md'], ALL).size, 0);
  for (const file of ['app/app/build.gradle.kts', 'app/settings.gradle.kts', 'app/buildSrc/src/main/kotlin/CrapScore.kt', 'tools/quality/gate.mjs']) {
    assert.deepEqual([...selectChecks([file], ALL)], ['comment-policy', 'decision-records'], file);
  }
});

test('a shell script, a workflow, a Dockerfile or the hadolint config selects infra-lint, comment-policy and decision-records', () => {
  for (const file of ['app/entrypoint.sh', '.github/workflows/ci.yml', 'console/Dockerfile', 'app/e2e/Dockerfile', '.hadolint.yaml']) {
    assert.deepEqual([...selectChecks([file], ALL)], ['infra-lint', 'comment-policy', 'decision-records'], file);
  }
  assert.deepEqual([...selectChecks(['.github/ISSUE_TEMPLATE/bug.yml'], ALL)], ['comment-policy', 'decision-records']);
  assert.equal(selectChecks(['app/gradlew'], ALL).size, 0);
});

test('a change to any source the comment policy lexes, its budgets or CHANGELOG.md selects comment-policy', () => {
  const checks = ALL;
  for (const file of ['console/lib/a.ts', `${SRC}/A.kt`, 'clients/python/homer_langgraph/gates.py', '.github/workflows/ci.yml', 'tools/quality/gate.mjs', 'app/gradle.properties', 'tools/quality/comment-policy-budgets.json', 'CHANGELOG.md']) {
    assert.ok(selectChecks([file], checks).has('comment-policy'), file);
  }
  assert.ok(selectChecks(['app/e2e/fixtures/agents/echo/agent.yaml'], checks).has('comment-policy'), 'a hand-written fixture');
  for (const file of ['docs/x.md', 'plugins/homer-authoring/schemas/a.json', 'app/app/src/test/resources/claude/a.jsonl', 'app/gradle/wrapper/gradle-wrapper.properties']) {
    assert.ok(!selectChecks([file], checks).has('comment-policy'), file);
  }
});

test('the records, a watched version file or any source the comment policy reads selects decision-records', () => {
  for (const file of ['SECURITY.md', 'docs/workarounds.md', 'clients/python/requirements.lock']) {
    assert.deepEqual([...selectChecks([file], ALL)], ['decision-records'], file);
  }
  for (const file of ['app/gradle/libs.versions.toml', 'console/package.json', 'console/lib/a.ts', `${SRC}/A.kt`, 'console/Dockerfile']) {
    assert.ok(selectChecks([file], ALL).has('decision-records'), file);
  }
  assert.ok(!selectChecks(['docs/x.md'], ALL).has('decision-records'));
});

test('--only narrows the selection and alone selects a warn-mode check', () => {
  assert.deepEqual([...selectChecks(['console/lib/a.ts'], ALL, ['eslint-warnings', 'detekt'])], ['eslint-warnings']);
  assert.deepEqual([...selectChecks(['console/lib/a.ts'], ALL, ['mutation-console'])], ['mutation-console']);
  assert.ok(!selectChecks(['console/lib/a.ts'], ALL).has('mutation-console'));
  assert.deepEqual([...selectChecks([`${SRC}/A.kt`], ALL, ['mutation-backend'])], ['mutation-backend']);
  assert.ok(!selectChecks([`${SRC}/A.kt`], ALL).has('mutation-backend'));
  assert.equal(selectChecks(['console/lib/a.ts'], ALL, ['mutation-backend']).size, 0);
  // PIT mutates :app only.
  assert.equal(selectChecks(['app/homer-runner/src/main/kotlin/R.kt', `${TEST}/ATest.kt`], ALL, ['mutation-backend']).size, 0);
  assert.throws(() => selectChecks([], ALL, ['nope']), /unknown check nope/);
});

test('skipped-tests is CI-only: no change selects it, and --only naming it is refused', () => {
  const everything = [`${SRC}/A.kt`, `${TEST}/ATest.kt`, 'console/lib/a.ts', 'clients/python/homer_langgraph/gates.py', '.github/workflows/ci.yml', 'tools/quality/skipped-tests.mjs'];
  assert.ok(!selectChecks(everything, ALL).has('skipped-tests'));
  assert.throws(() => selectChecks(everything, ALL, ['skipped-tests']), /skipped-tests reads CI's reports only/);
  assert.throws(() => selectChecks(everything, ALL, ['crap', 'skipped-tests']), /skipped-tests reads CI's reports only/);
});

test('kotlinFile splits a Kotlin source path', () => {
  assert.deepEqual(kotlinFile(`${SRC}/services/Foo.kt`), { module: 'app', sourceSet: 'main', dir: 'homer/app/services', name: 'Foo' });
  assert.deepEqual(kotlinFile('app/agentdebug/src/test/kotlin/Root.kt'), { module: 'agentdebug', sourceSet: 'test', dir: '', name: 'Root' });
  assert.equal(kotlinFile('console/lib/a.ts'), null);
});

test('declaredNames lists top-level types and functions, extension receivers left out', () => {
  const source = [
    'package x',
    'data class Foo(val a: Int)',
    'internal sealed interface Bar',
    'private object Baz',
    'fun <T> Route.fooRoutes(deps: T) {}',
    'suspend fun run() = Unit',
    '    fun nested() {}',
  ].join('\n');
  assert.deepEqual(declaredNames(source), ['Foo', 'Bar', 'Baz', 'fooRoutes', 'run']);
});

test('relatedTests: a changed test runs itself; a main file its own tests, else the tests naming it', () => {
  const files = {
    [`${TEST}/services/FooServiceTest.kt`]: 'package homer.app.services\nclass FooServiceTest',
    [`${TEST}/services/FooServicePropertyTest.kt`]: 'package homer.app.services\nclass FooServicePropertyTest',
    [`${TEST}/routes/RoutesTest.kt`]: 'package homer.app.routes\n// uses redact()',
    [`${TEST}/OtherTest.kt`]: 'package homer.app\nclass OtherTest',
    [`${SRC}/services/FooService.kt`]: 'package homer.app.services\nclass FooService',
    [`${SRC}/Redaction.kt`]: 'package homer.app\nfun redact(s: String) = s',
    [`${SRC}/Lonely.kt`]: 'package homer.app\nclass Lonely',
  };
  const read = (f) => files[f];
  const tests = Object.keys(files).filter((f) => f.endsWith('Test.kt'));
  const changed = [`${SRC}/services/FooService.kt`, `${SRC}/Redaction.kt`, `${SRC}/Lonely.kt`, `${TEST}/OtherTest.kt`, 'app/e2e/src/main/kotlin/E.kt', 'console/x.ts'];
  const { tests: related, unmeasured } = relatedTests(changed, tests, read);
  assert.deepEqual(
    [...related.get('app')].sort(),
    ['homer.app.OtherTest', 'homer.app.routes.RoutesTest', 'homer.app.services.FooServicePropertyTest', 'homer.app.services.FooServiceTest'],
  );
  assert.deepEqual(unmeasured, [`${SRC}/Lonely.kt`, 'app/e2e/src/main/kotlin/E.kt']);
});

test('relatedTests reads a file name with regex characters literally', () => {
  const files = {
    [`${SRC}/A(1).kt`]: 'package homer.app\nclass Odd',
    [`${TEST}/OddTest.kt`]: 'package homer.app\n// Odd',
    [`${TEST}/OtherTest.kt`]: 'package homer.app\n// A1',
  };
  const { tests } = relatedTests([`${SRC}/A(1).kt`], [`${TEST}/OddTest.kt`, `${TEST}/OtherTest.kt`], (f) => files[f]);
  assert.deepEqual([...tests.get('app')], ['homer.app.OddTest']);
});

test('a runner-protocol change runs its own module tests and the backend checks', () => {
  const main = 'app/runner-protocol/src/main/kotlin/homer/app/runners/TarStreams.kt';
  const testFile = 'app/runner-protocol/src/test/kotlin/homer/app/runners/TarStreamsTest.kt';
  const files = { [main]: 'package homer.app.runners\nobject TarStreams', [testFile]: 'package homer.app.runners\nclass TarStreamsTest' };
  const { tests, unmeasured } = relatedTests([main], [testFile], (f) => files[f]);
  assert.deepEqual([...tests.get('runner-protocol')], ['homer.app.runners.TarStreamsTest']);
  assert.deepEqual(unmeasured, []);
  assert.ok(selectChecks([main], ALL).has('crap'));
  assert.deepEqual(gradleTasks({ modules: new Set(['runner-protocol']), tests, covered: new Set(['runner-protocol']), crap: true }), [
    ':runner-protocol:testClasses',
    ':runner-protocol:test',
    '--tests',
    'homer.app.runners.TarStreamsTest*',
    ':runner-protocol:crapReport',
  ]);
});

test('gradleTasks lints the changed modules when asked', () => {
  assert.deepEqual(gradleTasks({ modules: new Set(['app']), tests: new Map(), covered: new Set(), lint: true }), [':app:testClasses', ':app:ktlintCheck']);
});

test('gradleTasks compiles changed modules, filters tests and reports coverage of covered modules', () => {
  const tests = new Map([
    ['app', new Set(['homer.app.BTest', 'homer.app.ATest'])],
    ['agentdebug', new Set(['homer.agentdebug.CTest'])],
  ]);
  assert.deepEqual(gradleTasks({ modules: new Set(['app', 'architecture']), tests, covered: new Set(['app']), crap: true, architecture: true, queryPlans: true }), [
    ':app:testClasses',
    ':architecture:testClasses',
    ':agentdebug:test',
    '--tests',
    'homer.agentdebug.CTest*',
    ':app:test',
    '--tests',
    'homer.app.ATest*',
    '--tests',
    'homer.app.BTest*',
    ':app:crapReport',
    ':architecture:test',
    ':app:queryPlanReport',
  ]);
});

test('gradleTasks runs a module whole above the related-test bound', () => {
  const many = new Set(Array.from({ length: 41 }, (_, i) => `homer.app.T${i}Test`));
  assert.deepEqual(gradleTasks({ modules: new Set(), tests: new Map([['app', many]]), covered: new Set(['app']), crap: false }), [':app:test', ':app:koverXmlReport']);
});

test('buildFailures reports compile errors, failed tests and failed tasks, not architecture rules', () => {
  const log = [
    '> Task :app:compileKotlin FAILED',
    'e: file:///repo/app/app/src/main/kotlin/A.kt:4:54 Unchecked cast',
    '> Task :app:test',
    'FooTest > bar() FAILED',
    '> Task :app:test FAILED',
    '> Task :architecture:test',
    'ArchitectureRulesTest > rule() FAILED',
    '> Task :architecture:test FAILED',
    '> Task :app:queryPlanReport FAILED',
    '> Task :app:ktlintMainSourceSetCheck FAILED',
    '/repo/app/app/src/main/kotlin/B.kt:266:73 Argument should be on a separate line',
    'BUILD FAILED in 6s',
  ].join('\n');
  assert.deepEqual(buildFailures(log, '/repo').map((f) => `${f.path}:${f.line} ${f.message}`), [
    'app/app/src/main/kotlin/A.kt:4 Unchecked cast',
    ':app:test:0 FooTest > bar() failed',
    'app/app/src/main/kotlin/B.kt:266 ktlint: Argument should be on a separate line',
    ':app:queryPlanReport:0 failed; see the log',
  ]);
  assert.deepEqual(buildFailures('> Task :app:queryPlanReport FAILED\nBUILD FAILED', '/repo', new Set([':app:queryPlanReport'])), []);
  assert.deepEqual(buildFailures('BUILD FAILED', '/repo').map((f) => f.message), ['build failed; see the log']);
});

test('fromCodeQuality keeps the end line a CRAP entry carries', () => {
  const entry = { description: 'd', severity: 'minor', location: { path: 'a.kt', lines: { begin: 3, end: 9 } } };
  assert.deepEqual(fromCodeQuality([entry]), [{ path: 'a.kt', line: 3, end: 9, message: 'd', severity: 'minor' }]);
});

test('scope: line-scoped checks keep findings on changed lines; others mark findings outside the change', () => {
  const changed = new Map([['a.kt', new Set([5])]]);
  const crap = [
    { path: 'a.kt', line: 3, end: 6, message: 'spans 5' },
    { path: 'a.kt', line: 7, end: 9, message: 'after' },
    { path: 'b.kt', line: 5, message: 'other file' },
  ];
  assert.deepEqual(scope('crap', crap, changed).map((f) => f.message), ['spans 5']);
  assert.deepEqual(scope('unused-console', crap, changed).map((f) => Boolean(f.outside)), [false, false, true]);
  assert.deepEqual(scope('build', [{ path: ':app:test', line: 0 }], changed), [{ path: ':app:test', line: 0 }]);
});

test('consoleErrors reads ESLint errors (not warnings) and tsc errors as repo paths', () => {
  const eslint = JSON.stringify([
    {
      filePath: '/repo/console/lib/a.ts',
      messages: [
        { severity: 2, line: 3, ruleId: 'no-undef', message: "'x' is not defined." },
        { severity: 1, line: 4, ruleId: 'no-console', message: 'warning only' },
      ],
    },
  ]);
  const tsc = "lib/b.ts(7,5): error TS2322: Type 'string' is not assignable to type 'number'.\n";
  assert.deepEqual(consoleErrors(eslint, tsc, '/repo/console').map((f) => `${f.path}:${f.line} ${f.message}`), [
    "console/lib/a.ts:3 eslint: no-undef: 'x' is not defined.",
    "console/lib/b.ts:7 tsc: TS2322: Type 'string' is not assignable to type 'number'.",
  ]);
  assert.deepEqual(consoleErrors('', '', '/repo/console'), []);
});

test('asPaths keeps a changed path that looks like an option a path (CWE-88)', () => {
  assert.deepEqual(asPaths(['--config=evil.ts', 'lib/a.ts']), ['./--config=evil.ts', './lib/a.ts']);
});

/** A consoleBuild context over a fake root (no filesystem access: exists and tool are injected). */
function consoleBuildContext() {
  const reported = [];
  return {
    ctx: { root: '/repo', changed: new Map([['console/lib/a.ts', new Set([1])]]), report: (...args) => reported.push(args) },
    reported,
  };
}

test('consoleBuild skips next typegen when next-env.d.ts exists, and runs eslint and tsc', () => {
  const { ctx, reported } = consoleBuildContext();
  const ran = [];
  const status = consoleBuild(ctx, {
    exists: (p) => p.endsWith('next-env.d.ts'),
    tool: (dir, name, args) => {
      ran.push([name, args]);
      return { name, status: 0, stdout: name === 'eslint' ? '[]' : '' };
    },
  });
  assert.equal(status, undefined);
  assert.deepEqual(ran.map(([name, args]) => name), ['eslint', 'tsc']);
  assert.deepEqual(reported, [['build', [], undefined]]);
});

test('consoleBuild runs next typegen when next-env.d.ts is missing, then eslint and tsc', () => {
  const { ctx, reported } = consoleBuildContext();
  let generated = false;
  const ran = [];
  consoleBuild(ctx, {
    exists: (p) => p.endsWith('next-env.d.ts') && generated,
    tool: (dir, name, args) => {
      ran.push([name, args]);
      if (name === 'next') {
        assert.deepEqual(args, ['typegen']);
        generated = true;
      }
      return { name, status: 0, stdout: name === 'eslint' ? '[]' : '' };
    },
  });
  assert.deepEqual(ran.map(([name]) => name), ['next', 'eslint', 'tsc']);
  assert.deepEqual(reported, [['build', [], undefined]]);
});

test('consoleBuild reports an error and skips eslint and tsc when next typegen fails or writes nothing', () => {
  for (const typegenStatus of [1, 0]) {
    const { ctx, reported } = consoleBuildContext();
    const ran = [];
    consoleBuild(ctx, {
      exists: () => false,
      tool: (dir, name) => {
        ran.push(name);
        return { name, status: typegenStatus, stdout: '' };
      },
    });
    assert.deepEqual(ran, ['next'], `typegen status ${typegenStatus}`);
    assert.equal(reported.length, 1);
    assert.deepEqual(reported[0].slice(0, 2), ['build', []]);
    assert.match(reported[0][2], /next typegen failed to write console\/next-env\.d\.ts/);
  }
});

test('consoleBuild reports findings without an error when eslint and tsc exit non-zero having found errors', () => {
  const { ctx, reported } = consoleBuildContext();
  consoleBuild(ctx, {
    exists: (p) => p.endsWith('next-env.d.ts'),
    tool: (dir, name) => ({
      name,
      status: 1,
      stdout:
        name === 'eslint'
          ? JSON.stringify([{ filePath: '/repo/console/lib/a.ts', messages: [{ severity: 2, line: 3, ruleId: 'no-undef', message: "'x' is not defined." }] }])
          : 'lib/a.ts(7,5): error TS2322: Type `string` is not assignable to type `number`.\n',
    }),
  });
  assert.deepEqual(reported.map(([check, findings]) => findings.map((f) => `${f.path}:${f.line} ${f.message}`)), [
    ['console/lib/a.ts:3 eslint: no-undef: ' + "'x' is not defined.", 'console/lib/a.ts:7 tsc: TS2322: Type `string` is not assignable to type `number`.'],
  ]);
  assert.equal(reported[0][2], undefined);
});

test('consoleBuild reports a tool exiting non-zero with no findings as broken, per tool', () => {
  for (const broken of ['eslint', 'tsc']) {
    const { ctx, reported } = consoleBuildContext();
    consoleBuild(ctx, {
      exists: (p) => p.endsWith('next-env.d.ts'),
      tool: (dir, name) => ({ name, status: name === broken ? 1 : 0, stdout: name === 'eslint' ? '[]' : '' }),
    });
    assert.equal(reported.length, 1, broken);
    assert.deepEqual(reported[0].slice(0, 2), ['build', []]);
    assert.match(reported[0][2], new RegExp(`^${broken} exited 1; see reports/quality/changed/${broken}\\.log$`));
  }
});

test('consoleBuild keeps a non-zero tsc that found its own errors out of the broken list', () => {
  const { ctx, reported } = consoleBuildContext();
  consoleBuild(ctx, {
    exists: (p) => p.endsWith('next-env.d.ts'),
    tool: (dir, name) => ({ name, status: name === 'tsc' ? 1 : 0, stdout: name === 'tsc' ? 'lib/a.ts(7,5): error TS6133: `y` is declared but its value is never read.\n' : '[]' }),
  });
  assert.deepEqual(reported, [
    ['build', [{ path: 'console/lib/a.ts', line: 7, message: 'tsc: TS6133: `y` is declared but its value is never read.', severity: 'major' }], undefined],
  ]);
});

test('formatFindings prints path:line, a bare path for line 0, the outside marker and errors', () => {
  const rows = [
    { name: 'build', list: [{ path: ':app:test', line: 0, message: 'FooTest > bar() failed' }] },
    {
      name: 'unused-console',
      list: [
        { path: 'console/lib/a.ts', line: 3, message: 'unused export a' },
        { path: 'console/lib/b.ts', line: 1, message: 'unused file', outside: true },
      ],
    },
    { name: 'detekt', list: [], error: 'detektMain exited 1' },
    { name: 'crap', list: [] },
  ];
  assert.equal(
    formatFindings(rows),
    [
      '',
      'build:',
      '  :app:test  FooTest > bar() failed',
      '',
      'unused-console:',
      '  console/lib/a.ts:3  unused export a',
      '  console/lib/b.ts:1  unused file  (outside the change)',
      '',
      'detekt: error: detektMain exited 1',
    ].join('\n'),
  );
});

test('reportStep reports the findings infra-lint wrote into its directory', () => {
  const out = fs.mkdtempSync(path.join(os.tmpdir(), 'changed-infra-'));
  const reported = [];
  const finding = { path: '.github/workflows/ci.yml', line: 3, severity: 'major', message: 'zizmor artipacked: credential persistence' };
  try {
    reportStep('infra-lint', (...args) => reported.push(args), ([dir]) => writeCheck(dir, 'infra-lint', 'lint', [finding]), out);
    assert.equal(reported.length, 1);
    const [check, findings, error] = reported[0];
    assert.equal(check, 'infra-lint');
    assert.equal(error, undefined);
    assert.deepEqual(findings.map((f) => [f.path, f.line, f.message]), [[finding.path, 3, finding.message]]);
  } finally {
    fs.rmSync(out, { recursive: true, force: true });
  }
});

test('reportStep reports the findings comment-policy wrote, and a thrown error under its own row', () => {
  const out = fs.mkdtempSync(path.join(os.tmpdir(), 'changed-comments-'));
  const reported = [];
  const finding = { path: 'console/a.ts', line: 1, severity: 'minor', message: 'todo: TODO in a comment' };
  try {
    reportStep('comment-policy', (...args) => reported.push(args), ([dir]) => writeCheck(dir, 'comment-policy', 'comments', [finding]), out);
    reportStep(
      'comment-policy',
      (...args) => reported.push(args),
      () => {
        throw new Error('tools/quality/comment-policy-budgets.json: unknown rule nope');
      },
      out,
    );
    assert.deepEqual(reported[0][0], 'comment-policy');
    assert.deepEqual(reported[0][1].map((f) => [f.path, f.line, f.message]), [['console/a.ts', 1, finding.message]]);
    assert.deepEqual(reported[1], ['comment-policy', [], 'tools/quality/comment-policy-budgets.json: unknown rule nope']);
  } finally {
    fs.rmSync(out, { recursive: true, force: true });
  }
});

test('reportStep reports the findings decision-records wrote, and a thrown error under its own row', () => {
  const out = fs.mkdtempSync(path.join(os.tmpdir(), 'changed-records-'));
  const reported = [];
  const finding = { path: 'docs/workarounds.md', line: 5, severity: 'minor', message: 'W-001: gradle:ktor is now 3.5.1, not 3.5.0' };
  try {
    reportStep('decision-records', (...args) => reported.push(args), ([dir]) => writeCheck(dir, 'decision-records', 'records', [finding]), out);
    reportStep(
      'decision-records',
      (...args) => reported.push(args),
      () => {
        throw new Error('EACCES: docs/workarounds.md');
      },
      out,
    );
    assert.deepEqual(reported[0][0], 'decision-records');
    assert.deepEqual(reported[0][1].map((f) => [f.path, f.line, f.message]), [['docs/workarounds.md', 5, finding.message]]);
    assert.deepEqual(reported[1], ['decision-records', [], 'EACCES: docs/workarounds.md']);
  } finally {
    fs.rmSync(out, { recursive: true, force: true });
  }
});

test('reportStep runs the check into its own directory under reports/quality/changed, and a run that wrote nothing reports none', () => {
  const reported = [];
  const runs = [];
  reportStep('decision-records', (...args) => reported.push(args), (argv) => runs.push(argv));
  assert.deepEqual(runs, [[path.join('reports', 'quality', 'changed', 'decision-records')]]);
  assert.deepEqual(reported, [['decision-records', []]]);
});

test('a tool infra-lint cannot run is an error of the check, and an error row fails the diff mode', () => {
  const reported = [];
  reportStep(
    'infra-lint',
    (...args) => reported.push(args),
    () => {
      throw new Error('hadolint did not run (ENOENT)');
    },
    path.join(os.tmpdir(), 'never-written'),
  );
  assert.deepEqual(reported, [['infra-lint', [], 'hadolint did not run (ENOENT)']]);
  const rows = results([{ name: 'infra-lint', mode: 'required' }], new Map([['infra-lint', []]]), new Map([['infra-lint', 'hadolint did not run (ENOENT)']]), new Map());
  assert.equal(rows.find((r) => r.name === 'infra-lint').status, 'error');
});

test('changedLinesOf covers the whole tree, so a finding outside app/ and console/ is inside the change when its file changed', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'changed-tree-'));
  const git = (...args) => execFileSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@t', ...args], { cwd: root, encoding: 'utf8' }).trim();
  const write = (file, text) => {
    fs.mkdirSync(path.dirname(path.join(root, file)), { recursive: true });
    fs.writeFileSync(path.join(root, file), text);
  };
  try {
    git('init', '-q');
    write('.github/workflows/ci.yml', 'on: push\njobs: {}\n');
    write('tools/x.sh', '#!/bin/sh\n');
    write('console/lib/a.ts', 'a\n');
    git('add', '.');
    git('commit', '-q', '-m', 'base');
    const base = git('rev-parse', 'HEAD');
    write('.github/workflows/ci.yml', 'on: push\njobs: { a: {} }\n');
    write('console/lib/a.ts', 'b\n');

    const changed = changedLinesOf(base, root);
    assert.deepEqual(changed, new Map([['.github/workflows/ci.yml', new Set([2])], ['console/lib/a.ts', new Set([1])]]));
    const found = [
      { path: '.github/workflows/ci.yml', line: 1, message: 'in a changed file' },
      { path: 'tools/x.sh', line: 1, message: 'in an unchanged file' },
    ];
    assert.deepEqual(scope('infra-lint', found, changed).map((f) => [f.path, Boolean(f.outside)]), [
      ['.github/workflows/ci.yml', false],
      ['tools/x.sh', true],
    ]);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('results gives each selected check its status, and drops a build row that did not run', () => {
  const finding = { path: 'tools/x.sh', line: 1, message: 'SC2086' };
  const checks = [
    { name: 'clean', mode: 'required' },
    { name: 'strict', mode: 'required' },
    { name: 'lenient', mode: 'warn' },
    { name: 'skipped', mode: 'required' },
  ];
  const found = new Map([
    ['clean', []],
    ['strict', [finding]],
    ['lenient', [finding]],
  ]);
  const rows = results(checks, found, new Map(), new Map());
  assert.deepEqual(
    rows.map((r) => [r.name, r.status, r.findings]),
    [
      ['clean', 'ok', 0],
      ['strict', 'failed', 1],
      ['lenient', 'warning', 1],
      ['skipped', 'not run', 0],
    ],
  );

  const withBuild = results(checks, new Map([...found, ['build', []]]), new Map(), new Map());
  assert.deepEqual(withBuild[0], { name: 'build', mode: 'required', findings: 0, list: [], status: 'ok', error: undefined, missing: [] });
});

test('requireConsoleModules names the npm ci fix when console/node_modules is missing', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'changed-modules-'));
  try {
    assert.throws(() => requireConsoleModules(root), /console\/node_modules is missing: run `npm ci` in console\//);
    fs.mkdirSync(path.join(root, 'console', 'node_modules'), { recursive: true });
    assert.doesNotThrow(() => requireConsoleModules(root));
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('changed.mjs refuses a console change without console/node_modules, naming npm ci', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'changed-guard-'));
  const git = (...args) => execFileSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@t', ...args], { cwd: root, encoding: 'utf8' }).trim();
  try {
    git('init', '-q');
    fs.writeFileSync(path.join(root, 'README.md'), 'x\n');
    git('add', '.');
    git('commit', '-q', '-m', 'base');
    fs.mkdirSync(path.join(root, 'console'), { recursive: true });
    fs.writeFileSync(path.join(root, 'console', 'x.ts'), 'export const x = 1\n');

    const result = spawnSync(process.execPath, [path.join(import.meta.dirname, 'changed.mjs'), '--base', 'HEAD'], { cwd: root, encoding: 'utf8' });
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, /console\/node_modules is missing: run `npm ci` in console\//);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});
