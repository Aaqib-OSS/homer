import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import { main, parseArgs, plan, rowsFor, runStep } from '../verify.mjs';

const SRC = 'app/app/src/main/kotlin/homer/app';
const MODELS = `${SRC}/models`;

test('every §5 row is selected by its own paths', () => {
  const cases = [
    ['app/**', [`${SRC}/services/Foo.kt`], ['app']],
    ['app/buildSrc/** alone', ['app/buildSrc/src/main/kotlin/CrapScore.kt'], ['app/buildSrc']],
    ['console/**', ['console/lib/a.ts'], ['console']],
    ['clients/python/**', ['clients/python/homer_langgraph/gates.py'], ['clients/python']],
    ['tools/quality/**', ['tools/quality/gate.mjs'], ['tools/quality']],
    ['verify.mjs itself', ['tools/verify.mjs'], ['tools/quality']],
    ['a shell script', ['tools/ci/run.sh'], ['infra']],
    ['a workflow', ['.github/workflows/ci.yml'], ['infra']],
    ['a Dockerfile', ['Dockerfile'], ['infra']],
    ['the hadolint config', ['.hadolint.yaml'], ['infra']],
    ['site/**', ['site/scripts/assemble.mjs'], ['site']],
    ['a tracked *.md', ['README.md'], ['site']],
    ['a published file', ['docs/homer-feature-atlas.html'], ['site']],
    ['an ADR', ['docs/adr/0082-quality-reports-report-first.md'], ['site']],
    ['the schemas', ['app/schemas/homer-agent.schema.json'], ['app', 'site', 'contract']],
    ['AGENT.md', ['app/AGENT.md'], ['app', 'site', 'contract']],
    ['SERVER.md', ['app/SERVER.md'], ['app', 'site', 'contract']],
    ['Agent.kt', [`${MODELS}/Agent.kt`], ['app', 'contract']],
    ['AppConfig.kt', [`${MODELS}/AppConfig.kt`], ['app', 'contract']],
    ['an issue template', ['.github/ISSUE_TEMPLATE/bug.yml'], ['community templates']],
    ['the pull request template', ['.github/pull_request_template.md'], ['site', 'community templates']],
  ];
  for (const [what, files, expected] of cases) assert.deepEqual(rowsFor(files), expected, what);
});

test('a change over several rows selects them in table order, one step per command', () => {
  assert.deepEqual(rowsFor([`${SRC}/services/Foo.kt`, 'README.md']), ['app', 'site']);
  const steps = plan([`${SRC}/services/Foo.kt`, 'README.md']);
  assert.deepEqual(
    steps.map((step) => step.rows),
    [['app'], ['site'], ['site'], ['site']],
  );
  assert.deepEqual(steps[0].argv, ['app/gradlew', '-p', 'app', 'ktlintFormat', ':app:test', ':app:checkThirdPartyNotices']);
  assert.deepEqual(steps.slice(1).map((step) => step.argv.join(' ')), ['npm ci', 'npm test', 'npm run docs:build']);
});

test('two rows sharing one command run it once, naming both', () => {
  const steps = plan([`${MODELS}/AppConfig.kt`]);
  assert.equal(steps.length, 1);
  assert.deepEqual(steps[0].rows, ['app', 'contract']);
});

test('a change matching no row selects none and runs nothing', () => {
  assert.deepEqual(rowsFor(['.gitignore']), []);
  let called = 0;
  const out = main([], { files: ['.gitignore'], run: () => (called += 1, 0) });
  assert.match(out, /nothing to run/);
  assert.equal(called, 0);
});

test('--dry-run prints the plan and runs nothing', () => {
  let called = 0;
  const out = main(['--dry-run'], { files: ['console/lib/a.ts'], run: () => (called += 1, 0) });
  assert.match(out, /cd console && npm run lint/);
  assert.match(out, /cd console && npm run licenses:check/);
  assert.equal(called, 0);
});

test('the first failing command stops the rest', () => {
  const ran = [];
  const run = (step) => {
    ran.push(step.argv.join(' '));
    return ran.length === 2 ? 1 : 0;
  };
  assert.throws(() => main([], { files: ['console/lib/a.ts'], run, log: () => {}, exists: () => true }), /exited 1/);
  assert.equal(ran.length, 2);
});

test('a path that reads as an option or shell text only selects rows; argv is unchanged', () => {
  const files = ['tools/$(x).sh', '--foo.md'];
  assert.deepEqual(rowsFor(files), ['infra', 'site']);
  const steps = plan(files);
  assert.deepEqual(steps[0].argv, ['node', 'tools/quality/infra-lint.mjs']);
  assert.ok(steps.every((step) => step.argv.every((arg) => !arg.includes('$(x)') && !arg.includes('--foo'))));
});

test('a Gradle row without JAVA_HOME fails before any command runs', () => {
  let called = 0;
  assert.throws(() => main([], { files: [`${SRC}/services/Foo.kt`], env: {}, run: () => (called += 1, 0) }), /JAVA_HOME is not set/);
  assert.equal(called, 0);
});

test('the plan and the progress print no environment value', () => {
  const lines = [];
  const out = main([], { files: [`${SRC}/services/Foo.kt`], env: { JAVA_HOME: '/secret/jdk-25' }, run: () => 0, log: (line) => lines.push(line) });
  assert.doesNotMatch(`${out}${lines.join('')}`, /secret/);
  assert.match(lines.join(''), /verify: app: app\/gradlew -p app ktlintFormat/);
  assert.match(out, /1 command\(s\) green/);
});

test('parseArgs accepts --dry-run alone and rejects anything else', () => {
  assert.deepEqual(parseArgs(['--dry-run']), { dryRun: true });
  assert.deepEqual(parseArgs([]), { dryRun: false });
  assert.throws(() => parseArgs(['--fast']), /unknown argument --fast/);
});

test('a console change on a checkout without console/node_modules fails before any command runs', () => {
  let called = 0;
  assert.throws(
    () => main([], { files: ['console/lib/a.ts'], exists: () => false, run: () => (called += 1, 0) }),
    /console\/node_modules is missing: run `npm ci` in console\//,
  );
  assert.equal(called, 0);
});

test('runStep resolves a step cwd under the root and runs it there', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'verify-step-'));
  try {
    fs.mkdirSync(path.join(root, 'sub'), { recursive: true });
    const out = path.join(root, 'cwd.txt');
    const status = runStep(
      { cwd: 'sub', argv: [process.execPath, '-e', 'require("fs").writeFileSync(process.argv[1], process.cwd())', out] },
      { root, env: process.env },
    );
    assert.equal(status, 0);
    assert.equal(fs.readFileSync(out, 'utf8'), path.join(root, 'sub'));
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('runStep reports a non-zero exit as the status, and a command that never ran as a failure', () => {
  const ctx = { root: process.cwd(), env: process.env };
  assert.equal(runStep({ cwd: '', argv: [process.execPath, '-e', 'process.exit(3)'] }, ctx), 3);
  assert.equal(runStep({ cwd: '', argv: ['verify-mjs-no-such-command'] }, ctx), 1);
});

test('the spawned script plans the repository it runs in', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'verify-e2e-'));
  const git = (...args) => execFileSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@t', ...args], { cwd: root, encoding: 'utf8' }).trim();
  try {
    git('init', '-q');
    fs.writeFileSync(path.join(root, 'README.md'), 'x\n');
    git('add', '.');
    git('commit', '-q', '-m', 'base');
    git('branch', 'origin/main');
    fs.mkdirSync(path.join(root, 'console'), { recursive: true });
    fs.writeFileSync(path.join(root, 'console', 'x.ts'), 'export const x = 1\n');

    const result = spawnSync(process.execPath, [path.join(import.meta.dirname, '../verify.mjs'), '--dry-run'], { cwd: root, encoding: 'utf8' });
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /verify\.mjs plan \(dry run\): 4 command\(s\)/);
    assert.match(result.stdout, /console: cd console && npm run lint/);
    assert.doesNotMatch(result.stdout, /README\.md/);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});
