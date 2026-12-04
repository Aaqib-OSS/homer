import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import fc from 'fast-check';
import { findings, main, parseLabels, parseRules, RULES_FILE } from './doc-companions.mjs';

const rules = parseRules(fs.readFileSync(RULES_FILE, 'utf8'));
const MAIN = 'app/app/src/main/kotlin/homer/app';
const ruleNames = (files, labels) => findings(rules, files, labels).map((f) => f.stableKey.split(':')[1]);

// One changed file per rule, which fires that rule alone once the changelog is there too.
const TRIGGERS = {
  changelog: ['console/lib/api/client.ts'],
  'http-api': [`${MAIN}/routes/RunRoutes.kt`, 'CHANGELOG.md', 'app/e2e/src/test/kotlin/E2eTest.kt'],
  'server-config': [`${MAIN}/models/ServerConfig.kt`, 'CHANGELOG.md'],
  'agent-env': [`${MAIN}/EnvConstants.kt`, 'CHANGELOG.md'],
  'schema-migrations': [`${MAIN}/services/persistence/SchemaMigrations.kt`, 'CHANGELOG.md'],
  'quality-checks': ['tools/quality/checks.json'],
  e2e: [`${MAIN}/routes/RunRoutes.kt`, 'CHANGELOG.md', 'app/README.md'],
};

test('every rule fires on its own source changed without its companion', () => {
  assert.deepEqual(Object.keys(TRIGGERS).sort(), rules.map((r) => r.name).sort());
  for (const [name, files] of Object.entries(TRIGGERS)) assert.deepEqual(ruleNames(files), [name], name);
});

test('a changed companion silences its rule', () => {
  const satisfied = {
    changelog: ['console/lib/api/client.ts', 'CHANGELOG.md'],
    'http-api': [...TRIGGERS['http-api'], 'app/README.md'],
    'server-config': [...TRIGGERS['server-config'], 'app/SERVER.md', 'app/schemas/homer-config.schema.json'],
    'agent-env': [...TRIGGERS['agent-env'], 'app/AGENT.md'],
    'schema-migrations': [...TRIGGERS['schema-migrations'], `${MAIN}/services/persistence/CLAUDE.md`],
    'quality-checks': ['tools/quality/checks.json', 'docs/quality-checks.md'],
    e2e: [...TRIGGERS.e2e, 'app/e2e/fixtures/agents/x/agent.yaml'],
  };
  for (const [name, files] of Object.entries(satisfied)) assert.deepEqual(ruleNames(files), [], name);
});

test('a rule with two companions names only the one the change leaves out', () => {
  const [finding] = findings(rules, [`${MAIN}/models/AppConfig.kt`, 'CHANGELOG.md', 'app/SERVER.md']);
  assert.match(finding.message, /^server-config \(CLAUDE\.md §10\): .+AppConfig\.kt changed, but not app\/schemas\/homer-config\.schema\.json$/);
  assert.equal(finding.path, `${MAIN}/models/AppConfig.kt`);
});

test('the no-changelog label silences the changelog rule only', () => {
  const files = [`${MAIN}/routes/RunRoutes.kt`];
  assert.deepEqual(ruleNames(files, []), ['changelog', 'http-api', 'e2e']);
  assert.deepEqual(ruleNames(files, ['no-changelog']), ['http-api', 'e2e']);
  assert.deepEqual(ruleNames(files, ['no-doc']), ['changelog', 'http-api', 'e2e']);
});

test('an empty diff, and a diff of tests, docs or other files only, report nothing', () => {
  assert.deepEqual(findings(rules, []), []);
  const unrelated = [`${MAIN}/runners/CLAUDE.md`, 'console/lib/api/client.test.ts', 'app/app/src/test/kotlin/homer/app/ATest.kt', 'README.md'];
  assert.deepEqual(findings(rules, unrelated), []);
});

test('the finding names the first changed source and how many more there are, and how to silence a labelled rule', () => {
  const [finding] = findings(rules, ['console/lib/b.ts', 'console/app/a.tsx']);
  assert.equal(finding.path, 'console/app/a.tsx');
  assert.equal(finding.message, 'changelog (CLAUDE.md §8): console/app/a.tsx and 1 more changed, but not CHANGELOG.md; label the pull request `no-changelog` when none is due');
});

test('no rule fires when its companions changed, whatever else changed', () => {
  const everyCompanion = rules.flatMap((r) => r.companions.map((g) => g.replace('**', 'x')));
  const anyPath = fc.array(fc.stringMatching(/^[a-z]{1,4}(\/[a-zA-Z.]{1,6}){0,4}$/), { maxLength: 8 });
  fc.assert(fc.property(anyPath, (files) => findings(rules, [...files, ...everyCompanion]).length === 0));
});

test("every glob of the repository's rules matches a tracked file, so a moved file cannot silence its rule", () => {
  const root = path.resolve(import.meta.dirname, '..', '..');
  const tracked = execFileSync('git', ['ls-files', '-z'], { cwd: root, encoding: 'utf8' }).split('\0').filter(Boolean);
  for (const rule of rules) {
    for (const glob of [...rule.paths, ...rule.companions, ...(rule.except ?? [])]) {
      assert.ok(tracked.some((f) => path.posix.matchesGlob(f, glob)), `${rule.name}: ${glob} matches no tracked file`);
    }
  }
});

test('a malformed rule is an error, not a rule that never fires', () => {
  assert.throws(() => parseRules('{}'), /no "rules" array/);
  assert.throws(() => parseRules('{"rules":[{"name":"x","see":"y","paths":[],"companions":["a"]}]}'), /malformed rule/);
  assert.throws(() => parseRules('{"rules":[{"name":"x","see":"y","paths":["a"],"companions":["b"],"except":"c"}]}'), /malformed rule/);
  for (const label of ['1', '["x"]', '""']) {
    assert.throws(() => parseRules(`{"rules":[{"name":"x","see":"y","paths":["a"],"companions":["b"],"label":${label}}]}`), /malformed rule/, label);
  }
  assert.equal(parseRules('{"rules":[{"name":"x","see":"y","paths":["a"],"companions":["b"]}]}').length, 1);
  assert.equal(parseRules('{"rules":[{"name":"x","see":"y","paths":["a"],"companions":["b"],"label":"skip"}]}')[0].label, 'skip');
});

test('labels are a JSON array of names; unset or null on a push is none', () => {
  assert.deepEqual(parseLabels(undefined), []);
  assert.deepEqual(parseLabels('null'), []);
  assert.deepEqual(parseLabels('["no-changelog", 3]'), ['no-changelog']);
});

/** A fresh git repository as the working directory, restored and removed after test `t`. */
function tempRepo(t) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'doc-companions-'));
  const cwd = process.cwd();
  t.after(() => {
    process.chdir(cwd);
    fs.rmSync(root, { recursive: true, force: true });
  });
  const git = (...args) => execFileSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@t', ...args], { cwd: root, encoding: 'utf8' }).trim();
  const write = (file) => {
    fs.mkdirSync(path.join(root, path.dirname(file)), { recursive: true });
    fs.writeFileSync(path.join(root, file), `${file} ${Math.random()}`);
  };
  const commit = (message) => {
    git('add', '-A');
    git('commit', '-qm', message);
    return git('rev-parse', 'HEAD');
  };
  git('init', '-q');
  process.chdir(root);
  return { git, write, commit };
}

test('main reads the committed change against the base and writes the gate files; no base reports itself skipped', (t) => {
  const { write, commit } = tempRepo(t);
  write('README.md');
  const base = commit('base');
  write('console/lib/a.ts');
  commit('change');
  write('console/lib/uncommitted.ts');

  const report = main([base, 'out'], { PR_LABELS: '[]' });
  assert.match(report, /^Changed code without its changelog or canonical doc: 1 finding\(s\)\nconsole\/lib\/a\.ts:1 {2}changelog/);
  assert.equal(fs.readFileSync('out/doc-companions-summary.txt', 'utf8'), 'findings=1\nfiles=1\n');
  main([base, 'labelled'], { PR_LABELS: '["no-changelog"]' });
  assert.equal(fs.readFileSync('labelled/doc-companions-summary.txt', 'utf8'), 'findings=0\nfiles=1\n');
  main([undefined, 'push'], {});
  assert.equal(fs.readFileSync('push/doc-companions-summary.txt', 'utf8'), 'findings=0\nskipped=no pull-request base\n');
});

test('a deleted source still fires its rule, and a deleted companion counts as changed', (t) => {
  const { git, write, commit } = tempRepo(t);
  for (const file of ['console/lib/a.ts', 'tools/quality/checks.json', 'docs/quality-checks.md']) write(file);
  const base = commit('base');
  git('rm', '-q', 'console/lib/a.ts');
  const deletedSource = commit('delete a source');
  assert.match(main([base, 'deleted-source'], {}), /^console\/lib\/a\.ts:1 {2}changelog .+a\.ts changed, but not CHANGELOG\.md/m);

  write('tools/quality/checks.json');
  git('rm', '-q', 'docs/quality-checks.md');
  commit('delete a companion');
  assert.match(main([deletedSource, 'deleted-companion'], {}), /: 0 finding\(s\)\n$/);
});
