import type { LlmEvent, LlmTurnStatus, LlmUsage } from '@/types/homer';

// CWE-400: one event can hold a multi-MiB payload, so a count cap alone does
// not bound memory; bound each event and the buffer total. See ADR-0070.
export const MAX_LLM_EVENT_CHARS = 64 * 1024;

const NOTE_SUFFIX = " characters, too large to show here; the command's raw output artifact has it in full]";

// Exceeding the depth reports an oversized value, so a deeply nested payload is
// clipped, never walked unbounded.
const MAX_LLM_SIZE_DEPTH = 256;

// A UTF-16 unit JSON.stringify writes as more than itself: a quote, a backslash,
// a control character or a surrogate (paired ones take the per-unit walk too).
const ESCAPED_UNIT = /["\\\u0000-\u001f\ud800-\udfff]/;

/**
 * Serialized length of a JSON string, counted without allocating it, including
 * the \uXXXX inflation of control characters and lone surrogates. O(cap), not O(s).
 */
export function boundedStringSize(s: string, cap: number): number {
  if (cap < 2 || ESCAPED_UNIT.test(s.length < cap ? s : s.slice(0, cap - 1))) return walkedStringSize(s, cap);
  return s.length <= cap - 2 ? s.length + 2 : cap + 1;
}

/** {@link boundedStringSize} unit by unit, stopping once `cap` is passed. */
export function walkedStringSize(s: string, cap: number): number {
  let size = 2; // opening and closing quote
  for (let i = 0; i < s.length; i++) {
    if (isSurrogatePairAt(s, i)) { size += 2; i++; continue; } // surrogate pair
    size += escapedUnitSize(s.charCodeAt(i));
    if (size > cap) return size;
  }
  return size;
}

/** Whether `s` holds a high surrogate at `i` followed by a low one. */
function isSurrogatePairAt(s: string, i: number): boolean {
  const unit = s.charCodeAt(i);
  if (unit < 0xd800 || unit > 0xdbff || i + 1 >= s.length) return false;
  const next = s.charCodeAt(i + 1);
  return next >= 0xdc00 && next <= 0xdfff;
}

// Control characters JSON escapes in two characters (\b \t \n \f \r); the rest take six (\uXXXX).
const SHORT_ESCAPES = new Set([0x08, 0x09, 0x0a, 0x0c, 0x0d]);

/** Serialized length of one UTF-16 unit outside a surrogate pair. */
function escapedUnitSize(unit: number): number {
  if (unit === 0x22 || unit === 0x5c) return 2; // \" and \\
  if (unit < 0x20) return SHORT_ESCAPES.has(unit) ? 2 : 6;
  if (unit >= 0xd800 && unit <= 0xdfff) return 6; // lone surrogate escapes as \uXXXX
  return 1; // printable ASCII, DEL and non-ASCII serialize as themselves
}

/**
 * Bounds the cost of measuring a payload value: walks it in place, only until the
 * cap is passed, counting every JSON-significant character so the result never
 * falls below the serialized size. May overshoot the cap (CWE-400, ADR-0070).
 */
function boundedSize(value: unknown, cap: number, depth = 0): number {
  if (depth > MAX_LLM_SIZE_DEPTH) return Number.MAX_SAFE_INTEGER;
  if (typeof value === 'string') return boundedStringSize(value, cap);
  if (Array.isArray(value)) return boundedArraySize(value, cap, depth);
  if (value !== null && typeof value === 'object') return boundedObjectSize(value, cap, depth);
  return primitiveSize(value);
}

/** Serialized size of a non-string primitive, a function or a symbol. */
function primitiveSize(value: unknown): number {
  if (typeof value === 'number') return Number.isFinite(value) ? String(value).length : 4;
  if (typeof value === 'boolean') return value ? 4 : 5;
  return 4; // null, undefined, a function or symbol serialize as null, or are skipped
}

function boundedArraySize(value: unknown[], cap: number, depth: number): number {
  let size = 2; // brackets
  for (const item of value) {
    size += boundedSize(item, cap, depth + 1) + 1; // comma
    if (size > cap) return size;
  }
  return size;
}

function boundedObjectSize(value: object, cap: number, depth: number): number {
  // Walked in place — `Object.entries` would materialize every key before the
  // cap could abort, the cost this walk exists to bound.
  let size = 2; // braces
  for (const key in value) {
    if (!Object.prototype.hasOwnProperty.call(value, key)) continue;
    size += boundedStringSize(key, cap) + 1 // quotes and colon
      + boundedSize((value as Record<string, unknown>)[key], cap, depth + 1) + 1; // comma
    if (size > cap) return size;
  }
  return size;
}

/** The field of each event kind the pre-pass can replace with the note. */
function clippableField(event: LlmEvent): unknown {
  switch (event.type) {
    case 'tool_call': return event.input;
    case 'tool_result': return event.output;
    case 'assistant_message': return event.text;
    case 'turn_end': return event.resultText;
    case 'session_start': return event.tools;
    case 'transient_error': return event.message;
    case 'prompt': return event.text;
    // CWE-400: a frame can carry an unknown kind no arm matches; offer the whole
    // event so an oversized one takes the transient-error note (ADR-0070).
    default: return event;
  }
}

/**
 * CWE-400: measures the whole event, since a known kind can carry an undeclared
 * extra field the payload walk is blind to (ADR-0070).
 */
function wholeEventSize(event: LlmEvent, cap: number): number {
  return boundedSize(event, cap);
}

function replaceClippableField(event: LlmEvent, note: string): LlmEvent {
  switch (event.type) {
    case 'tool_call': return { ...event, input: note };
    case 'tool_result': return { ...event, output: note };
    case 'assistant_message': return { ...event, text: note };
    case 'turn_end': return { ...event, resultText: note };
    case 'session_start': return { ...event, tools: [] };
    case 'transient_error': return { ...event, message: note };
    case 'prompt': return { ...event, text: note };
    // CWE-400: an unknown or absent discriminator has no payload field to reduce,
    // so the whole event degrades to the transient-error note (ADR-0070).
    default: return { type: 'transient_error', message: note };
  }
}

/**
 * Length of the first identity scalar (id, name, model, status reason, ...) past
 * the cap, or null. It cannot be reduced to the note, so an oversized one takes
 * the transient-error fallback.
 */
function oversizedScalarSize(event: LlmEvent): number | null {
  for (const scalar of identityScalars(event)) {
    // CWE-20: a malformed frame can carry a non-string scalar
    // (an array id, a null model) the cast hid — gate the walk on `typeof`.
    if (typeof scalar !== 'string') continue;
    const size = boundedStringSize(scalar, MAX_LLM_EVENT_CHARS);
    if (size > MAX_LLM_EVENT_CHARS) return size;
  }
  return null;
}

/** The identity scalars of each event kind, in the order they are checked. */
function identityScalars(event: LlmEvent): (string | null)[] {
  switch (event.type) {
    case 'tool_call': return [event.id, event.name, event.messageId];
    case 'tool_result': return [event.id];
    case 'assistant_message': return [event.messageId, event.model];
    case 'session_start': return [event.sessionId, event.model];
    case 'turn_end': return [event.model, stopReason(event.status)];
    case 'transient_error': return []; // the message is the payload field, not a scalar
    case 'prompt': return []; // the text is the payload field, not a scalar
    // CWE-400: an unknown or absent discriminator has no
    // known identity scalars to check; the pre-pass handles the whole event.
    default: return [];
  }
}

/** A failed or stopped turn's reason, or null for any other status. */
function stopReason(status: LlmTurnStatus | null | undefined): string | null {
  // CWE-20: `status` can be missing, null or shaped wrong on a malformed frame;
  // reading `.type` must not throw (ADR-0070).
  return typeof status?.type === 'string'
    && (status.type === 'failed' || status.type === 'stopped')
    && typeof status.reason === 'string'
    ? status.reason : null;
}

export function transientNote(note: string): { event: LlmEvent; size: number } {
  const fallback: LlmEvent = { type: 'transient_error', message: note };
  return { event: fallback, size: JSON.stringify(fallback).length };
}

/**
 * CWE-20: a malformed frame can carry `event: null` or omit it; such an event has
 * no payload to bound and degrades to the transient-error note (ADR-0070).
 */
export function shapedEvent(event: LlmEvent | null | undefined): LlmEvent | null {
  return event !== null && typeof event === 'object' ? event : null;
}

const LLM_USAGE_FIELDS = ['input', 'output', 'cacheRead', 'cacheWrite', 'reasoning'] as const;

function isLlmUsage(value: unknown): value is LlmUsage {
  if (value === null || typeof value !== 'object') return false;
  return LLM_USAGE_FIELDS.every((field) => {
    const v = (value as Record<string, unknown>)[field];
    return typeof v === 'number' && Number.isFinite(v);
  });
}

function isLlmTurnStatus(value: unknown): value is LlmTurnStatus {
  if (value === null || typeof value !== 'object') return false;
  const type = (value as Record<string, unknown>).type;
  if (type === 'success') return true;
  if (type === 'failed' || type === 'stopped') {
    return typeof (value as Record<string, unknown>).reason === 'string';
  }
  return false;
}

/**
 * CWE-20: whether every field the renderer reads unguarded has the declared shape;
 * an unsafe event degrades to the transient-error note (ADR-0070).
 */
export function isRenderSafe(event: LlmEvent): boolean {
  switch (event.type) {
    case 'turn_end': return isLlmTurnStatus(event.status) && isLlmUsage(event.usage);
    case 'assistant_message': return typeof event.text === 'string';
    case 'prompt': return typeof event.text === 'string';
    default: return true;
  }
}

/**
 * Replaces an oversized event's payload field with a note so a held event stays
 * within MAX_LLM_EVENT_CHARS; one still oversized becomes a transient-error note.
 * Returns the event and its size. Measures in place before any stringify (CWE-400, ADR-0070).
 */
export function clipLlmEvent(event: LlmEvent): { event: LlmEvent; size: number } {
  // Measure the whole event in place before any stringify, then reduce the
  // payload field when it alone is at or past the cap (CWE-400, ADR-0070).
  const wholeSize = wholeEventSize(event, MAX_LLM_EVENT_CHARS);
  const fieldSize = boundedSize(clippableField(event), MAX_LLM_EVENT_CHARS);
  let note: string | null = null;
  let clipped: LlmEvent = event;
  if (fieldSize >= MAX_LLM_EVENT_CHARS) {
    note = `[${fieldSize}${NOTE_SUFFIX}`;
    clipped = replaceClippableField(event, note);
  }

  const scalarSize = oversizedScalarSize(event);
  if (scalarSize !== null) return transientNote(`[${scalarSize}${NOTE_SUFFIX}`);

  if (wholeSize >= MAX_LLM_EVENT_CHARS) {
    // CWE-400: the size hides outside the payload field; reduce, re-measure, and
    // degrade to the transient-error note if it persists (ADR-0070).
    if (note === null) {
      note = `[${wholeSize}${NOTE_SUFFIX}`;
      clipped = replaceClippableField(event, note);
    }
    if (boundedSize(clipped, MAX_LLM_EVENT_CHARS) >= MAX_LLM_EVENT_CHARS) {
      return transientNote(note);
    }
  }

  return serializedClip(event, clipped, note);
}

/**
 * Serializes the reduced event once and keeps it when it fits, else returns the
 * transient-error note. `note` is the one the pre-pass applied, or null.
 */
function serializedClip(
  event: LlmEvent,
  clipped: LlmEvent,
  note: string | null,
): { event: LlmEvent; size: number } {
  let size = JSON.stringify(clipped).length;
  if (size > MAX_LLM_EVENT_CHARS && note === null) {
    // The walk reported the event under the cap but its serialized form is past it;
    // apply the note as the pre-pass would have.
    note = `[${size}${NOTE_SUFFIX}`;
    clipped = replaceClippableField(event, note);
    size = JSON.stringify(clipped).length;
  }
  if (size <= MAX_LLM_EVENT_CHARS) return { event: clipped, size };
  return transientNote(note ?? `[${size}${NOTE_SUFFIX}`);
}
