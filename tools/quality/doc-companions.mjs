/**
 * doc-companions (ADR-0082): a pull request changing a file a `doc-companions.json` rule names, but not its companions.
 * Usage (repository root): PR_LABELS='["label"]' node tools/quality/doc-companions.mjs [base sha] [out dir]; no base, no diff.
 */
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { runMain, writeCheck } from './lib.mjs';

const CHECK = 'doc-companions';
const TITLE = 'Changed code without its changelog or canonical doc';
export const RULES_FILE = path.join(import.meta.dirname, 'doc-companions.json');

const matchesAny = (file, globs = []) => globs.some((glob) => path.posix.matchesGlob(file, glob));
const isGlobList = (value) => Array.isArray(value) && value.length > 0 && value.every((g) => typeof g === 'string' && g !== '');

/** The rules of a `doc-companions.json` text; a rule without a name, `see`, `paths` or `companions` is an error. */
export function parseRules(text) {
  const { rules } = JSON.parse(text);
  if (!Array.isArray(rules)) throw new Error('doc-companions.json: no "rules" array');
  for (const rule of rules) {
    const valid = typeof rule.name === 'string' && typeof rule.see === 'string' && isGlobList(rule.paths) && isGlobList(rule.companions);
    if (!valid || (rule.except !== undefined && !isGlobList(rule.except))) throw new Error(`doc-companions.json: malformed rule ${JSON.stringify(rule)}`);
  }
  return rules;
}

/** The label names of a `PR_LABELS` value: a JSON array of strings; anything else (unset, `null` on a push) is none. */
export function parseLabels(value) {
  if (!value) return [];
  const labels = JSON.parse(value);
  return Array.isArray(labels) ? labels.filter((l) => typeof l === 'string') : [];
}

/** One finding per rule whose changed `paths` came without a change to each of its `companions`. */
export function findings(rules, files, labels = []) {
  return rules.flatMap((rule) => {
    if (rule.label && labels.includes(rule.label)) return [];
    const sources = files.filter((f) => matchesAny(f, rule.paths) && !matchesAny(f, rule.except)).sort();
    const missing = rule.companions.filter((glob) => !files.some((f) => path.posix.matchesGlob(f, glob)));
    if (sources.length === 0 || missing.length === 0) return [];
    const more = sources.length > 1 ? ` and ${sources.length - 1} more` : '';
    const silence = rule.label ? `; label the pull request \`${rule.label}\` when none is due` : '';
    return [
      {
        path: sources[0],
        line: 1,
        severity: 'minor',
        stableKey: `${CHECK}:${rule.name}`,
        message: `${rule.name} (${rule.see}): ${sources[0]}${more} changed, but not ${missing.join(', ')}${silence}`,
      },
    ];
  });
}

/** Repo-relative paths `base..head` adds, changes or deletes; renames are a deletion plus an addition. */
export function changedPaths(base, head = 'HEAD', cwd = process.cwd()) {
  const out = execFileSync('git', ['diff', '--name-only', '-z', '--no-renames', base, head, '--'], { cwd, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
  return out.split('\0').filter(Boolean);
}

export function main([base, outDir = `reports/quality/${CHECK}`], env = process.env) {
  if (!base) return writeCheck(outDir, CHECK, `${TITLE} (no pull request)`, [], { skipped: 'no pull-request base' });
  const files = changedPaths(base);
  const found = findings(parseRules(fs.readFileSync(RULES_FILE, 'utf8')), files, parseLabels(env.PR_LABELS));
  return writeCheck(outDir, CHECK, TITLE, found, { files: files.length });
}

runMain(import.meta, main);
