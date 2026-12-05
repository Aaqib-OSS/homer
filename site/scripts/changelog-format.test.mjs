import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { findings, unreleased } from './changelog-format.mjs'

const root = join(dirname(fileURLToPath(import.meta.url)), '../..')
// A document whose `[Unreleased]` bullets start on line 7, under a valid subsection, so a finding
// names that line.
const doc = (...lines) => ['# Changelog', '', '## [Unreleased]', '', '### Homer', '', ...lines].join('\n')
const at = (line, rule) => `CHANGELOG.md:${line}: ${rule}`
const OFF_FORM = 'entry is not `- **<Category>: <title>** — <one sentence>.` (Added, Changed, Deprecated, Removed, Fixed, Security or BREAKING)'
const UNGROUPED = 'bullet is not under a `### Homer` or `### Console` subsection'
const entry = (sentence) => `- **Added: t** — ${sentence}`
const sized = (n) => entry('x'.repeat(n - '- **Added: t** — '.length - 1) + '.')

test('the [Unreleased] section runs to the next release heading, with source line numbers', () => {
  assert.deepEqual(unreleased('## [Unreleased]\n\na\n\n## [1.0.0] - 2026-01-01\n\nb\n').map((l) => [l.line, l.text]), [[2, ''], [3, 'a'], [4, '']])
  assert.deepEqual(unreleased('# Changelog\n\n## [1.0.0]\n'), [])
})

test('a valid [Unreleased] section has no findings', () => {
  assert.deepEqual(findings(doc(
    '- **Added: `server.x` config** — Pins Homer to one version; non-matching runs fail.',
    '- **Security: reads are bounded** — A linked or over-cap file is refused (CWE-400). See [ADR-0047](docs/adr/0047-security-by-design-and-threat-model.md).',
    '- **BREAKING: `--token` is removed** — Pass the token in `HMR_RESULT_TOKEN`.',
    '',
    '### Console',
    '',
    "- **Changed: `agentdebug` loads its config** — It refuses unknown keys and extensions other than `.yaml`/`.json`.",
  )), [])
})

test('a subsection other than Homer or Console fails, naming its line and the bullets under it', () => {
  assert.deepEqual(findings(doc('### Build / CI', '', '- **Added: t** — A sentence.')), [
    at(7, '`### Build / CI` is not a `### Homer` or `### Console` subsection'),
    at(9, UNGROUPED),
  ])
})

test('a bullet with no subsection above it fails, naming the line', () => {
  assert.deepEqual(findings(['# Changelog', '', '## [Unreleased]', '', '- **Added: t** — A sentence.'].join('\n')), [at(5, UNGROUPED)])
})

test('an entry off the §8 form fails, naming the line', () => {
  for (const line of [
    '- Added: no bold prefix.',
    '- **Improved: a category the CHANGELOG does not use** — A sentence.',
    '- **Added: no dash separator** A sentence.',
    '- **Added: no trailing stop** — A sentence',
  ]) assert.deepEqual(findings(doc(line)), [at(7, OFF_FORM)], line)
})

test('an indented bullet is an entry of its own and fails the §8 form, naming its line', () => {
  assert.deepEqual(findings(doc('- **Added: a parent bullet** — A sentence.', '  - an indented bullet on its own line')), [at(8, OFF_FORM)])
})

test('an entry over 300 characters fails, naming the line; one at the cap passes', () => {
  assert.deepEqual(findings(doc(sized(300))), [])
  assert.deepEqual(findings(doc(sized(301))), [at(7, 'entry is 301 characters, over the 300 cap')])
})

test('an entry with more than one sentence fails, naming the line', () => {
  assert.deepEqual(findings(doc(entry('First sentence. Second sentence.'))), [at(7, 'entry has more than one sentence')])
})

test('an abbreviation period is not a sentence end', () => {
  assert.deepEqual(findings(doc('- **Added: `.yaml` and `.json` config files** — Accepts either format, e.g. the sample config, i.e. both, vs. the old single one, etc.')), [])
  assert.deepEqual(findings(doc(entry('Two sentences, vs. one abbreviation. Then another.'))), [at(7, 'entry has more than one sentence')])
})

test('a bullet wrapped over source lines is one rendered entry, named by its first line', () => {
  assert.deepEqual(findings(doc(
    '- **Added: bounded reads** — A linked or over-cap file is refused by the',
    'descriptor-checked read. See [ADR-0047](docs/adr/0047-security-by-design-and-threat-model.md).',
  )), [])
  assert.deepEqual(findings(doc(
    '- **Added: bounded reads** — A linked or over-cap file is refused by the',
    'descriptor-checked read. A second sentence.',
  )), [at(7, 'entry has more than one sentence')])
  assert.deepEqual(findings(doc('- **Added: t** — ' + 'x'.repeat(300) + ' and', 'the wrap pushes it over the cap.')), [
    at(7, 'entry is 354 characters, over the 300 cap'),
  ])
})

test('a fenced block in the section hides its lines from every rule', () => {
  assert.deepEqual(findings(doc(
    '```',
    '### Build / CI',
    '- **Improved: not an entry** — Two sentences here. And a [link](https://example.com/566).',
    '```',
  )), [])
})

test('a multi-line comment hides exactly its own lines: bullets after it are still checked, by their line', () => {
  assert.deepEqual(findings(doc(
    '- **Added: t** — A sentence.',
    '<!-- a comment that',
    'spans two lines - **Improved: not an entry** — Two sentences. And more. -->',
    '- **Changed: u** — Another sentence',
  )), [at(10, OFF_FORM)])
  assert.deepEqual(findings(doc(
    '- **Added: t** — A sentence.',
    '<!-- a comment that',
    'spans two lines -->',
    sized(301),
  )), [at(10, 'entry is 301 characters, over the 300 cap')])
  // An unclosed `<!--` runs to the end of the section (as rendered), silently hiding every later
  // bullet from every rule — the same decision `md-links.test.mjs` pins for the link check.
  assert.deepEqual(findings(doc('- **Added: t** — A sentence.', '<!-- never closed', sized(301))), [])
})

test('a paragraph continued after a blank line is part of the entry when indented, not when at column 0', () => {
  assert.deepEqual(findings(doc('- **Added: t** — First part.', '', '  Second part. Two sentences in one entry.')), [at(7, 'entry has more than one sentence')])
  assert.deepEqual(findings(doc('- **Added: t** — First part', '', '  continues as one sentence.')), [])
  assert.deepEqual(findings(doc('- **Added: t** — First part.', '', 'A paragraph at column 0 is no longer the entry.')), [])
  assert.deepEqual(findings(doc('- **Added: t** — First part.', '', 'A paragraph at column 0.', '- **Changed: u** — Two sentences. In one entry.')), [at(10, 'entry has more than one sentence')])
})

test('a link to anything but docs/adr fails, naming the line', () => {
  assert.deepEqual(findings(doc(entry('See [the guide](docs/guide.md).'))), [at(7, 'link to docs/guide.md is not under docs/adr/')])
  assert.deepEqual(findings(doc(entry('See [the issue](https://example.com/566).'))), [at(7, 'link to https://example.com/566 is not under docs/adr/')])
})

test('released sections are grandfathered, and a file without [Unreleased] has no findings', () => {
  const released = [
    '# Changelog', '', '## [Unreleased]', '', '### Homer', '', '- **Added: t** — A sentence.', '',
    '## [1.0.0] - 2026-01-01', '', '### Build / CI', '', `- **Improved: ${'x'.repeat(380)}** — One. Two.`,
  ].join('\n')
  assert.deepEqual(findings(released), [])
  assert.deepEqual(findings('# Changelog\n\n## [1.0.0] - 2026-01-01\n\n- **Improved: x** — One. Two.\n'), [])
})

test('the repository CHANGELOG [Unreleased] section is clean', () => {
  const text = readFileSync(join(root, 'CHANGELOG.md'), 'utf8')
  assert.ok(unreleased(text).length > 0, 'no [Unreleased] section found: has the heading moved?')
  assert.deepEqual(findings(text), [])
})
