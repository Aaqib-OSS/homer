import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { findings, unreleased } from './changelog-format.mjs'

const root = join(dirname(fileURLToPath(import.meta.url)), '../..')
// A document whose `[Unreleased]` bullets start on line 5, so a finding names that line.
const doc = (...lines) => ['# Changelog', '', '## [Unreleased]', '', ...lines].join('\n')
const at = (line, rule) => `CHANGELOG.md:${line}: ${rule}`
const OFF_FORM = 'entry is not `- **<Category>: <title>** — <one sentence>.` (Added, Changed, Deprecated, Removed, Fixed, Security or BREAKING)'
const entry = (sentence) => `- **Added: t** — ${sentence}`
const sized = (n) => entry('x'.repeat(n - '- **Added: t** — '.length - 1) + '.')

test('the [Unreleased] section runs to the next release heading, with source line numbers', () => {
  assert.deepEqual(unreleased('## [Unreleased]\n\na\n\n## [1.0.0] - 2026-01-01\n\nb\n').map((l) => [l.line, l.text]), [[2, ''], [3, 'a'], [4, '']])
  assert.deepEqual(unreleased('# Changelog\n\n## [1.0.0]\n'), [])
})

test('a valid [Unreleased] section has no findings', () => {
  assert.deepEqual(findings(doc(
    '### Homer',
    '',
    '- **Added: `server.x` config** — Pins Homer to one version; non-matching runs fail.',
    '- **Security: reads are bounded** — A linked or over-cap file is refused (CWE-400). See [ADR-0047](docs/adr/0047-security-by-design-and-threat-model.md).',
    '- **BREAKING: `--token` is removed** — Pass the token in `HMR_RESULT_TOKEN`.',
    '',
    '### Console',
    '',
    "- **Changed: `agentdebug` loads its config** — It refuses unknown keys and extensions other than `.yaml`/`.json`.",
  )), [])
})

test('a subsection other than Homer or Console fails, naming the line', () => {
  assert.deepEqual(findings(doc('### Build / CI', '', '- **Added: t** — A sentence.')), [
    at(5, '`### Build / CI` is not a `### Homer` or `### Console` subsection'),
  ])
})

test('an entry off the §8 form fails, naming the line', () => {
  for (const line of [
    '- Added: no bold prefix.',
    '- **Improved: a category the CHANGELOG does not use** — A sentence.',
    '- **Added: no dash separator** A sentence.',
    '- **Added: no trailing stop** — A sentence',
  ]) assert.deepEqual(findings(doc(line)), [at(5, OFF_FORM)], line)
})

test('an entry over 300 characters fails, naming the line; one at the cap passes', () => {
  assert.deepEqual(findings(doc(sized(300))), [])
  assert.deepEqual(findings(doc(sized(301))), [at(5, 'entry is 301 characters, over the 300 cap')])
})

test('an entry with more than one sentence fails, naming the line', () => {
  assert.deepEqual(findings(doc(entry('First sentence. Second sentence.'))), [at(5, 'entry has more than one sentence')])
})

test('a link to anything but docs/adr fails, naming the line', () => {
  assert.deepEqual(findings(doc(entry('See [the guide](docs/guide.md).'))), [at(5, 'link to docs/guide.md is not under docs/adr/')])
  assert.deepEqual(findings(doc(entry('See [the issue](https://example.com/566).'))), [at(5, 'link to https://example.com/566 is not under docs/adr/')])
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
