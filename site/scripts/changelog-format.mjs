// Format check of the CHANGELOG's `[Unreleased]` section (CLAUDE.md §8; docs/quality-checks.md):
// subsection, entry form, length and link targets; released sections are grandfathered.
import { linkTargets, scan } from './md-links.mjs'

const SUBSECTIONS = new Set(['### Homer', '### Console'])
const ENTRY = /^- \*\*(Added|Changed|Deprecated|Removed|Fixed|Security|BREAKING): .+?\*\* — (.+\.)$/
// The optional trailing `See [ADR-NNNN](docs/adr/…).`, which is a reference and not a second sentence.
const ADR_REFERENCE = /\s*See \[ADR-\d{4}\]\(docs\/adr\/[\w./-]+\)\.$/
const LINK = /\[([^\]]*)\]\([^)]*\)/g
const SENTENCE_END = /[.!?](?:\s|$)/g
const ABBREVIATION = /\b(?:e\.g|i\.e|etc|vs|cf)\./g
const HEADING = /^#{3,} /
const BULLET = /^ {0,3}- /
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

// The sentences an entry's prose carries: code spans blanked, abbreviation periods and the ADR
// reference and other link targets left out, so only the sentence's own full stops count.
function sentenceCount(prose) {
  return (prose.replace(ADR_REFERENCE, '').replace(LINK, '$1').replace(ABBREVIATION, '').match(SENTENCE_END) ?? []).length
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
  const lines = unreleased(text)
  // The section is scanned as a whole, so a fenced block or comment hides its lines from every rule
  // below; scan keeps one rendered line per source line, so the indexes line up.
  const rendered = scan(lines.map(({ text: entry }) => entry).join('\n')).text.split('\n')
  let subsection = null
  for (let i = 0; i < lines.length; i++) {
    const { line, text: entry } = lines[i]
    const shown = rendered[i]
    if (HEADING.test(shown)) {
      subsection = shown.trim()
      if (!SUBSECTIONS.has(subsection)) found.push(`CHANGELOG.md:${line}: \`${subsection}\` is not a \`### Homer\` or \`### Console\` subsection`)
    } else if (BULLET.test(shown)) {
      const [joined, last] = renderedEntry(lines, rendered, i)
      i = last
      if (!SUBSECTIONS.has(subsection)) found.push(`CHANGELOG.md:${line}: bullet is not under a \`### Homer\` or \`### Console\` subsection`)
      found.push(...entryFindings(joined).map((rule) => `CHANGELOG.md:${line}: ${rule}`))
    }
  }
  return found
}

// The entry a bullet renders to: the bullet line plus the lines the renderer joins into the same
// paragraph (lazy continuations, and blank-line-separated ones when indented); what ends it breaks the loop.
function renderedEntry(lines, rendered, at) {
  const parts = [lines[at].text.trim()]
  let last = at
  let blank = false
  for (let i = at + 1; i < lines.length; i++) {
    const shown = rendered[i]
    if (HEADING.test(shown) || BULLET.test(shown)) break
    if (shown.trim() === '') blank = true
    else if (blank && !/^\s/.test(shown)) break
    else {
      blank = false
      parts.push(lines[i].text.trim())
      last = i
    }
  }
  return [parts.join(' '), last]
}
