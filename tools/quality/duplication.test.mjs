import assert from 'node:assert/strict';
import { test } from 'node:test';
import { parseArgs, SCOPES, toFindings } from './duplication.mjs';

const clone = (first, start, lines, fragment = 'x') => ({
  firstFile: { name: first, start },
  secondFile: { name: 'app/B.kt', start: 40 },
  lines,
  tokens: lines * 5,
  fragment,
});

test('clones become findings at their first occurrence, largest first, major from 50 lines', () => {
  const findings = toFindings({ duplicates: [clone('app/A.kt', 3, 10), clone('console/c.ts', 1, 60)] });
  assert.deepEqual(
    findings.map((f) => [f.path, f.line, f.severity]),
    [
      ['console/c.ts', 1, 'major'],
      ['app/A.kt', 3, 'minor'],
    ],
  );
  assert.equal(findings[1].message, '10 duplicated lines (50 tokens), also at app/B.kt:40');
});

test('the stable key follows the fragment, not its position', () => {
  const [a] = toFindings({ duplicates: [clone('app/A.kt', 3, 10, 'same')] });
  const [b] = toFindings({ duplicates: [clone('app/A.kt', 30, 10, 'same')] });
  assert.equal(a.stableKey, b.stableKey);
});

test('no argument scans production code into duplication; tests scans the test sources into duplication-tests', () => {
  assert.deepEqual(parseArgs([]), { scope: SCOPES.production, outDir: 'reports/quality/duplication' });
  assert.deepEqual(parseArgs(['out/d']), { scope: SCOPES.production, outDir: 'out/d' });
  assert.deepEqual(parseArgs(['tests']), { scope: SCOPES.tests, outDir: 'reports/quality/duplication-tests' });
  assert.deepEqual(parseArgs(['tests', 'out/t']), { scope: SCOPES.tests, outDir: 'out/t' });
});

test('production leaves the tests out, and the test scope scans nothing but tests', () => {
  const production = SCOPES.production.args.join(' ');
  for (const tests of ['**/src/test/**', '**/*.test.*']) assert.ok(production.includes(tests), tests);
  assert.deepEqual(SCOPES.tests.args.slice(0, 2), ['--pattern', '{**/src/test/**/*.kt,**/*.test.ts,**/*.test.tsx}']);
});

test('the test scope counts only clones of 30 lines or more and skips generated directories', () => {
  const tests = SCOPES.tests.args;
  assert.equal(tests[tests.indexOf('--min-lines') + 1], '30');
  for (const generated of ['**/node_modules/**', '**/build/**', '**/.next/**', '**/coverage/**', '**/reports/**']) {
    assert.ok(tests[tests.indexOf('--ignore') + 1].split(',').includes(generated), generated);
  }
});
