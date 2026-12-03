/**
 * duplication / duplication-tests: copy-pasted blocks across the backend and console production sources,
 * or across their tests, found by jscpd (ADR-0082). From the repository root: duplication.mjs [tests] [out dir]
 */
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { runMain, sha1, writeCheck } from './lib.mjs';

const JSCPD = path.join(import.meta.dirname, 'node_modules', '.bin', 'jscpd');
const FORMATS = 'kotlin,typescript,tsx';
const GENERATED = ['**/node_modules/**', '**/build/**', '**/.next/**', '**/coverage/**', '**/reports/**'];
// Production code only: tests, build scripts, generated shadcn primitives, fixtures and tooling are left out.
const PRODUCTION_IGNORE = [
  ...GENERATED,
  '**/src/test/**',
  '**/*.test.*',
  '**/*.gradle.kts',
  'console/components/ui/**',
  'app/e2e/**',
  'app/buildSrc/**',
  'app/architecture/**',
  'tools/**',
  'example/**',
  'plugins/**',
  'docs/**',
  'clients/**',
  '.claude/**',
];
// Import and package lines repeat between any two files that use the same APIs; they are not copied logic.
const IMPORTS = String.raw`(?m)^\s*(import|package)\s.*$`;
const MAJOR_LINES = 50;

/** What each check scans. Tests repeat their arrange blocks by design, so only a long clone counts there. */
export const SCOPES = {
  production: { name: 'duplication', title: 'Duplicated code', args: ['--ignore', PRODUCTION_IGNORE.join(',')] },
  tests: {
    name: 'duplication-tests',
    title: 'Duplicated test code',
    args: ['--pattern', '{**/src/test/**/*.kt,**/*.test.ts,**/*.test.tsx}', '--ignore', GENERATED.join(','), '--min-lines', '30'],
  },
};

/** `[tests] [out dir]` → the scope to scan and where its report goes. */
export function parseArgs(argv) {
  const [scope, outDir] = argv[0] === 'tests' ? ['tests', argv[1]] : ['production', argv[0]];
  return { scope: SCOPES[scope], outDir: outDir ?? `reports/quality/${SCOPES[scope].name}` };
}

/** jscpd's JSON report → findings, one per clone at its first occurrence, largest first. */
export function toFindings(report) {
  return report.duplicates
    .map((clone) => {
      const other = `${clone.secondFile.name}:${clone.secondFile.start}`;
      return {
        path: clone.firstFile.name,
        line: clone.firstFile.start,
        lines: clone.lines,
        message: `${clone.lines} duplicated lines (${clone.tokens} tokens), also at ${other}`,
        // The fragment, not its line numbers, identifies the clone when the code around it moves.
        stableKey: `${clone.secondFile.name}|${sha1(clone.fragment ?? '')}`,
        severity: clone.lines >= MAJOR_LINES ? 'major' : 'minor',
      };
    })
    .sort((a, b) => b.lines - a.lines || a.path.localeCompare(b.path) || a.line - b.line);
}

export function main(argv) {
  const { scope, outDir } = parseArgs(argv);
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'jscpd-'));
  try {
    execFileSync(JSCPD, ['.', '--format', FORMATS, ...scope.args, '--ignore-pattern', IMPORTS, '--reporters', 'json', '--output', tmp, '--silent'], {
      stdio: ['ignore', 'ignore', 'inherit'],
    });
    const report = JSON.parse(fs.readFileSync(path.join(tmp, 'jscpd-report.json'), 'utf8'));
    const total = report.statistics.total;
    const extra = { duplicatedLines: total.duplicatedLines, percentage: total.percentage.toFixed(2), files: total.sources };
    return writeCheck(outDir, scope.name, scope.title, toFindings(report), extra).split('\n').slice(0, 21).join('\n') + '\n';
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
}

runMain(import.meta, main);
