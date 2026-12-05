/**
 * The §5 verify table of root CLAUDE.md as one command (ADR-0082, ADR-0084): maps the change since origin/main
 * onto the table's rows, runs each row's command once in table order and stops at the first non-zero exit. The row
 * table lives here alone; CLAUDE.md §5 and CONTRIBUTING.md point at it. Usage: node tools/verify.mjs [--dry-run].
 */
import { spawnSync } from 'node:child_process';
import path from 'node:path';
import { adrDir, assets, atlas, pages } from '../site/scripts/sources.mjs';
import { requireConsoleModules } from './quality/changed.mjs';
import { changedFiles, mergeBase, repoRoot } from './quality/git-diff.mjs';
import { reads as infraReads } from './quality/infra-lint.mjs';
import { runMain } from './quality/lib.mjs';

const APP_VERIFY = ['app/gradlew', '-p', 'app', 'ktlintFormat', ':app:test', ':app:checkThirdPartyNotices'];
// §5's contract paths: the schemas, the two canonical docs and the two models the §10 tests pin.
const CONTRACT = /^(?:app\/schemas\/|app\/(?:AGENT|SERVER)\.md$|app\/(?:.+\/)?(?:Agent|AppConfig)\.kt$)/;
// The site publishes the tracked markdown plus these; site/scripts/sources.mjs is their one list.
const PUBLISHED = new Set([...pages.map((page) => page.from), ...assets.map((asset) => asset.from), atlas]);

/**
 * The §5 rows in table order: `match` reads one repo-relative path, `steps` are `{cwd, argv}` pairs spawned without a
 * shell, and a `java` row needs JAVA_HOME. The contract row shares the app row's command, which dedups it to one run.
 */
export const ROWS = [
  {
    name: 'app',
    java: true,
    match: (file) => file.startsWith('app/') && !file.startsWith('app/buildSrc/'),
    steps: [{ cwd: '', argv: APP_VERIFY }],
  },
  {
    name: 'app/buildSrc',
    java: true,
    match: (file) => file.startsWith('app/buildSrc/'),
    steps: [{ cwd: '', argv: ['app/gradlew', '-p', 'app/buildSrc', 'check'] }],
  },
  {
    name: 'console',
    match: (file) => file.startsWith('console/'),
    steps: [
      { cwd: 'console', argv: ['npm', 'run', 'lint'] },
      { cwd: 'console', argv: ['npm', 'test'] },
      { cwd: 'console', argv: ['npm', 'run', 'build'] },
      { cwd: 'console', argv: ['npm', 'run', 'licenses:check'] },
    ],
  },
  {
    name: 'clients/python',
    match: (file) => file.startsWith('clients/python/'),
    steps: [
      { cwd: 'clients/python', argv: ['.venv/bin/ruff', 'check'] },
      { cwd: 'clients/python', argv: ['.venv/bin/pytest'] },
    ],
  },
  {
    name: 'tools/quality',
    match: (file) => file.startsWith('tools/quality/') || file === 'tools/verify.mjs',
    steps: [
      { cwd: 'tools/quality', argv: ['npm', 'ci'] },
      { cwd: 'tools/quality', argv: ['npm', 'test'] },
    ],
  },
  {
    name: 'infra',
    match: infraReads,
    steps: [{ cwd: '', argv: ['node', 'tools/quality/infra-lint.mjs'] }],
  },
  {
    name: 'site',
    match: (file) => file.startsWith('site/') || file.endsWith('.md') || file.startsWith(`${adrDir}/`) || PUBLISHED.has(file),
    steps: [
      { cwd: 'site', argv: ['npm', 'ci'] },
      { cwd: 'site', argv: ['npm', 'test'] },
      { cwd: 'site', argv: ['npm', 'run', 'docs:build'] },
    ],
  },
  {
    name: 'contract',
    java: true,
    match: (file) => CONTRACT.test(file),
    steps: [{ cwd: '', argv: APP_VERIFY }],
  },
  {
    name: 'community templates',
    java: true,
    match: (file) => file.startsWith('.github/ISSUE_TEMPLATE/') || file === '.github/pull_request_template.md',
    steps: [{ cwd: '', argv: ['app/gradlew', '-p', 'app', ':app:test', '--tests', 'homer.app.CommunityTemplatesTest'] }],
  },
];

/** The names of the §5 rows `files` selects, in table order. */
export function rowsFor(files) {
  return ROWS.filter((row) => files.some((file) => row.match(file))).map((row) => row.name);
}

/** The commands `files` selects: one entry per distinct `{cwd, argv}`, each naming every row that wanted it. */
export function plan(files) {
  const steps = [];
  for (const row of ROWS) {
    if (!files.some((file) => row.match(file))) continue;
    for (const { cwd, argv } of row.steps) {
      const key = `${cwd}\u0000${argv.join('\u0000')}`;
      const shared = steps.find((step) => step.key === key);
      if (shared) {
        if (!shared.rows.includes(row.name)) shared.rows.push(row.name);
      } else {
        steps.push({ key, rows: [row.name], cwd, argv, java: Boolean(row.java) });
      }
    }
  }
  return steps;
}

export function parseArgs(argv) {
  const options = { dryRun: false };
  for (const arg of argv) {
    if (arg === '--dry-run') options.dryRun = true;
    else throw new Error(`unknown argument ${arg}: usage: verify.mjs [--dry-run]`);
  }
  return options;
}

const command = ({ cwd, argv }) => (cwd ? `cd ${cwd} && ${argv.join(' ')}` : argv.join(' '));

const planText = (steps) =>
  `verify.mjs plan (dry run): ${steps.length} command(s)\n\n${steps.map((step) => `${step.rows.join(', ')}: ${command(step)}`).join('\n')}\n`;

/** Spawns `step` under `root` and returns its exit status; a command that never ran exits 1. */
export function runStep(step, { root, env }) {
  const result = spawnSync(step.argv[0], step.argv.slice(1), { cwd: path.join(root, step.cwd), env, stdio: 'inherit' });
  return result.status ?? 1;
}

function runPlan(steps, { root, env, run = runStep, log = (line) => process.stderr.write(line) }) {
  if (steps.some((step) => step.java) && !env.JAVA_HOME) {
    throw new Error('JAVA_HOME is not set: the §5 Gradle rows need a JDK 25 (CLAUDE.md §5)');
  }
  for (const step of steps) {
    log(`verify: ${step.rows.join(', ')}: ${command(step)}\n`);
    const status = run(step, { root, env });
    if (status !== 0) throw new Error(`verify: ${step.rows.join(', ')}: ${command(step)} exited ${status}`);
  }
  return `verify: ${steps.length} command(s) green\n`;
}

/** `deps.files`, `deps.run`, `deps.env`, `deps.root`, `deps.exists` and `deps.log` replace the change, the spawn, the environment, the root, the node_modules check and the output, for tests. */
export function main(argv, deps = {}) {
  const options = parseArgs(argv);
  const root = deps.root ?? repoRoot();
  const steps = plan(deps.files ?? changedFiles(mergeBase(root), root));
  if (steps.length === 0) return 'No verify row matches the change since origin/main: nothing to run.\n';
  if (options.dryRun) return planText(steps);
  // Before any spawn: a missing console/node_modules otherwise reads as an opaque tool error deep in the logs.
  if (steps.some((step) => step.rows.includes('console'))) requireConsoleModules(root, deps.exists);
  return runPlan(steps, { root, env: deps.env ?? process.env, run: deps.run, log: deps.log });
}

runMain(import.meta, main);
