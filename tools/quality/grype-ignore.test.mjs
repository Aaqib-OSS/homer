import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { parse } from 'yaml';
import { RISKS, parseRisks } from './decision-records.mjs';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const read = (file) => fs.readFileSync(path.join(ROOT, file), 'utf8');
const PINNED = ['name', 'version', 'type', 'location'];

/** Why `rule` would accept more than one finding of one binary's package version, or `null`. */
function looseness(rule, riskIds) {
  if (typeof rule?.vulnerability !== 'string' || rule.vulnerability === '') return 'names no vulnerability';
  if (!riskIds.has(rule.reason)) return `cites no ${RISKS} accepted risk: "${rule.reason}"`;
  const unpinned = PINNED.filter((key) => typeof rule.package?.[key] !== 'string' || rule.package[key] === '');
  return unpinned.length === 0 ? null : `leaves package ${unpinned.join(', ')} open, which grype reads as any`;
}

test('a rule missing a vulnerability, a known reason or an exact package field is loose', () => {
  const ids = new Set(['AR-16']);
  const pkg = { name: 'stdlib', version: 'go1.26.9', type: 'go-module', location: '/usr/bin/glab' };
  assert.equal(looseness({ vulnerability: 'GO-1', reason: 'AR-16', package: pkg }, ids), null);
  assert.match(looseness({ reason: 'AR-16', package: pkg }, ids), /no vulnerability/);
  assert.match(looseness({ vulnerability: 'GO-1', reason: 'AR-99', package: pkg }, ids), /AR-99/);
  assert.match(looseness({ vulnerability: 'GO-1', reason: 'AR-16', package: { ...pkg, version: undefined } }, ids), /version/);
  assert.match(looseness({ vulnerability: 'GO-1', reason: 'AR-16' }, ids), /name, version, type, location/);
});

test('every .grype.yaml ignore rule pins one advisory, an accepted risk and the exact package', () => {
  const riskIds = new Set(parseRisks(read(RISKS)).rows.map((row) => row.id));
  const rules = parse(read('.grype.yaml')).ignore;
  assert.ok(Array.isArray(rules) && rules.length > 0, '.grype.yaml has no ignore list');
  const loose = rules.map((rule, k) => [k, looseness(rule, riskIds)]).filter(([, why]) => why !== null);
  assert.deepEqual(loose, [], 'rules by index that accept more than the finding they name');
});
