// Format check of the CHANGELOG's `[Unreleased]` section (CLAUDE.md §8; docs/quality-checks.md):
// subsection, entry form, length and link targets; released sections are grandfathered.
import { linkTargets, scan } from './md-links.mjs'

const SUBSECTIONS = new Set(['### Homer', '### Console'])
const ENTRY = /^- \*\*(Added|Changed|Deprecated|Removed|Fixed|Security|BREAKING): .+?\*\* — (.+\.)$/
// The optional trailing `See [ADR-NNNN](docs/adr/…).`, which is a reference and not a second sentence.
const ADR_REFERENCE = /\s*See \[ADR-\d{4}\]\(docs\/adr\/[\w./-]+\)\.$/
const LINK = /\[([^\]]*)\]\([^)]*\)/g
const SENTENCE_END = /[.!?](?:\s|$)/g
const CAP = 300

/** The lines of the `[Unreleased]` section, with their 1-based source line numbers. */
export function unreleased(text) {
  const lines = text.split('\n')
  const at = lines.findIndex((line) => /^## \[Unreleased\]/.test(line))
  if (at === -1) return []
  const section = []
  for (let i = at + 1; i < lines.length && !/^## \[/.test(lines[i]); i++) section.push({ line: i + 1, text: lines[i] })
  return section
}

// The sentences an entry's prose carries: code spans blanked, the ADR reference and other link targets
// left out, so only the sentence's own full stops count.
function sentenceCount(prose) {
  return (prose.replace(ADR_REFERENCE, '').replace(LINK, '$1').match(SENTENCE_END) ?? []).length
}

function entryFindings(text) {
  const { prose } = scan(text)
  const sentence = ENTRY.exec(prose)?.[2]
  if (sentence === undefined) return ['entry is not `- **<Category>: <title>** — <one sentence>.` (Added, Changed, Deprecated, Removed, Fixed, Security or BREAKING)']
  const found = []
  const length = [...text].length
  if (length > CAP) found.push(`entry is ${length} characters, over the ${CAP} cap`)
  if (sentenceCount(sentence) > 1) found.push('entry has more than one sentence')
  for (const target of linkTargets(prose)) if (!target.startsWith('docs/adr/')) found.push(`link to ${target} is not under docs/adr/`)
  return found
}

/** One `CHANGELOG.md:<line>: <rule>` message per problem in the `[Unreleased]` section. */
export function findings(text) {
  const found = []
  for (const { line, text: entry } of unreleased(text)) {
    if (/^#{3,} /.test(entry)) {
      if (!SUBSECTIONS.has(entry.trim())) found.push(`CHANGELOG.md:${line}: \`${entry.trim()}\` is not a \`### Homer\` or \`### Console\` subsection`)
    } else if (entry.startsWith('- ')) {
      found.push(...entryFindings(entry).map((rule) => `CHANGELOG.md:${line}: ${rule}`))
    }
  }
  return found
}
