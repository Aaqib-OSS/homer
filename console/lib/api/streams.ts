'use client';

import { useCallback, useEffect, useRef, useState } from 'react';
import { useQueryClient, type QueryClient } from '@tanstack/react-query';
import { openStream, type StreamHandle, type StreamState } from './sse';
import { queryKeys } from './queries';
import { useActiveInstanceId } from '@/lib/instances/use-instances';
import type {
  LlmEvent,
  LlmStreamFrame,
  LlmTurnStatus,
  LlmUsage,
  LogChunkFrame,
  ProcessCmdFrame,
  ProcessListResponse,
  ProcessStatusFrame,
  QuestionAskedFrame,
  QuestionFrame,
  RunMessageFrame,
} from '@/types/homer';

// Only the flow summaries the events are about: a root's, or one already listing the run.
// A child new to its flow shows up on the summary's own poll or its parent's next event.
function invalidateFlowSummariesFor(queryClient: QueryClient, processIds: ReadonlySet<number>) {
  queryClient.invalidateQueries({
    queryKey: queryKeys.allFlowSummaries(),
    predicate: (query) =>
      processIds.has(query.queryKey[1] as number) ||
      ((query.state.data as ProcessListResponse | undefined)?.processes ?? []).some((p) => processIds.has(p.id)),
  });
}

const PROCESS_EVENTS: ReadonlySet<string> = new Set(['process.status', 'process.cmd']);
const QUESTION_EVENTS: ReadonlySet<string> = new Set(['question.asked', 'question.answered', 'question.expired']);
const MESSAGE_EVENTS: ReadonlySet<string> = new Set(['message.queued', 'message.delivered', 'message.undelivered']);

/** Runs `flush` on the next animation frame after any number of `schedule` calls. */
function createFrameScheduler(flush: () => void): { schedule: () => void; dispose: () => void } {
  let rafId: number | null = null;
  let cancelled = false;
  return {
    schedule() {
      if (rafId === null) rafId = requestAnimationFrame(() => { rafId = null; if (!cancelled) flush(); });
    },
    dispose() {
      cancelled = true;
      if (rafId !== null) cancelAnimationFrame(rafId);
    },
  };
}

export interface ProcessStatusStream {
  state: StreamState;
  /** False once the stream died of a 401: Reconnect is a permanent no-op there. */
  reconnectable?: boolean;
  reconnect: () => void;
}

interface ProcessStatusState {
  state: StreamState;
  reconnectable: boolean;
}

export function useProcessStatusStream(): ProcessStatusStream {
  const queryClient = useQueryClient();
  // Re-subscribe when the active instance changes so the stream reconnects to
  // the new backend rather than tailing the old one.
  const activeInstanceId = useActiveInstanceId();
  const [status, setStatus] = useState<ProcessStatusState>({ state: 'open', reconnectable: true });
  const handleRef = useRef<StreamHandle | null>(null);

  useEffect(() => {
    // Coalesced per animation frame, flushed after the burst so the last event's
    // state is always refetched.
    const pendingIds = new Set<number>();

    const flush = () => {
      const ids = new Set(pendingIds);
      pendingIds.clear();
      queryClient.invalidateQueries({ queryKey: queryKeys.allProcesses() });
      if (ids.size === 0) return;
      for (const processId of ids) {
        queryClient.invalidateQueries({ queryKey: queryKeys.process(processId) });
        // The artifact snapshot's X-File-Complete flag refreshes only here; without it
        // a finished run's open output dialog stays on the Live badge.
        queryClient.invalidateQueries({
          queryKey: queryKeys.artifactContentByProcess(processId),
        });
      }
      invalidateFlowSummariesFor(queryClient, ids);
    };
    const frame = createFrameScheduler(flush);

    const handle = openStream('/api/v1/stream/processes', {
      onStateChange: (state, opts) => setStatus({ state, reconnectable: opts.reconnectable }),
      onEvent(name, data) {
        if (PROCESS_EVENTS.has(name)) {
          const processId = (data as Partial<ProcessStatusFrame | ProcessCmdFrame>)?.processId;
          if (typeof processId === 'number') pendingIds.add(processId);
          frame.schedule();
        } else if (MESSAGE_EVENTS.has(name)) {
          const processId = (data as Partial<RunMessageFrame>)?.processId;
          if (typeof processId === 'number') {
            queryClient.invalidateQueries({ queryKey: queryKeys.runMessages(processId) });
          }
        } else if (QUESTION_EVENTS.has(name)) {
          const processId = (data as Partial<QuestionAskedFrame | QuestionFrame>)?.processId;
          queryClient.invalidateQueries({ queryKey: queryKeys.allQuestions() });
          // openQuestions counts ride the process list / detail responses.
          queryClient.invalidateQueries({ queryKey: queryKeys.allProcesses() });
          if (typeof processId === 'number') {
            queryClient.invalidateQueries({ queryKey: queryKeys.process(processId) });
            invalidateFlowSummariesFor(queryClient, new Set([processId]));
          }
        }
      },
    });
    handleRef.current = handle;
    return () => {
      handleRef.current = null;
      frame.dispose();
      handle.close();
    };
  }, [queryClient, activeInstanceId]);

  const reconnect = useCallback(() => handleRef.current?.reconnect(), []);

  return { state: status.state, reconnectable: status.reconnectable, reconnect };
}

export function useAgentReloadStream() {
  const queryClient = useQueryClient();
  const activeInstanceId = useActiveInstanceId();

  useEffect(() => {
    const handle = openStream('/api/v1/stream/agents', {
      onEvent(name) {
        // The frame is the reload-completed signal: an empty diff is a real completed
        // reload, so invalidate regardless of the diff.
        if (name === 'agent.reload') {
          queryClient.invalidateQueries({ queryKey: queryKeys.agents() });
          // The frame is the same scan the load-errors endpoint serves, so the
          // panel refetches even when someone else triggered the reload.
          queryClient.invalidateQueries({ queryKey: queryKeys.agentLoadErrors() });
        }
      },
    });
    return () => handle.close();
  }, [queryClient, activeInstanceId]);
}

export interface LogStreamState {
  content: string;
  /** Byte offset of the end of the log file in the source, whether or not `content` holds it all. */
  offset: number;
  ended: boolean;
  /** True once the buffer has dropped content past MAX_LOG_BUFFER_CHARS. */
  truncated: boolean;
}

/** The empty state a log stream starts from and returns to on every (re)subscribe. */
const EMPTY_LOG_STREAM: LogStreamState = { content: '', offset: 0, ended: false, truncated: false };

const utf8 = typeof TextEncoder !== 'undefined' ? new TextEncoder() : null;

function byteLength(s: string): number {
  return utf8 ? utf8.encode(s).length : s.length;
}

/**
 * The longest tail of `content` at or under `cap` characters: from just past the
 * first newline beyond the cap (unless that newline ends the content, which would
 * keep nothing), else a hard cut that keeps a surrogate pair whole.
 */
export function cappedTail(content: string, cap: number): string {
  if (content.length <= cap) return content;
  const cut = content.length - cap;
  const newline = content.indexOf('\n', cut);
  if (newline !== -1 && newline + 1 < content.length) return content.slice(newline + 1);
  const code = content.charCodeAt(cut);
  return content.slice(code >= 0xdc00 && code <= 0xdfff ? cut + 1 : cut);
}

interface LogBuffer {
  /** Appends a chunk, evicting the oldest content past the caps. */
  push(chunk: string): void;
  /** Marks the stream ended. */
  end(): void;
  /** Stops publishing and cancels a pending flush. */
  dispose(): void;
}

/**
 * Mutable log buffer published through `publish`: the normal path batches to once per
 * animation frame, but a push that would overflow the buffer folds and publishes
 * synchronously, so the cap holds even where no frame runs (a hidden tab).
 */
function createLogBuffer(publish: (state: LogStreamState) => void): LogBuffer {
  let content = '';
  let offset = 0;
  let ended = false;
  let truncated = false;
  const pending: string[] = [];
  let pendingChars = 0;

  // Coalesce the frame's chunks once: re-tailing per event would copy the whole capped tail each time.
  const foldPending = () => {
    content += pending.join('');
    pending.length = 0;
    pendingChars = 0;
    truncated ||= content.length > MAX_LOG_BUFFER_CHARS;
    content = cappedTail(content, MAX_LOG_BUFFER_CHARS);
  };
  const flush = () => {
    if (pending.length > 0) foldPending();
    publish({ content, offset, ended, truncated });
  };
  const frame = createFrameScheduler(flush);

  return {
    push(chunk) {
      // CWE-400: one chunk can be arbitrarily large, so only its tail reaches the
      // buffer; `offset` still counts every byte, keeping the resume contract (ADR-0070).
      offset += byteLength(chunk);
      const kept = cappedTail(chunk, MAX_LOG_CHUNK_CHARS);
      if (kept !== chunk) truncated = true;
      pending.push(kept);
      // A hidden tab gets no animation frames, so the cap cannot wait for one:
      // fold and publish as soon as the pending chunks would overflow the buffer.
      if ((pendingChars += kept.length) > MAX_LOG_BUFFER_CHARS) flush();
      frame.schedule();
    },
    end() {
      ended = true;
      frame.schedule();
    },
    dispose() {
      frame.dispose();
    },
  };
}

/**
 * Tails `GET /stream/processes/:id/logs` for one command. The buffer keeps only a
 * capped tail; state publishes once per animation frame, or synchronously as soon as a
 * push would overflow the cap (CWE-400, ADR-0070).
 */
export function useProcessLogStream({
  processId,
  cmd,
  stream,
  enabled,
}: {
  processId: number;
  cmd: number;
  stream: 'out' | 'err';
  enabled: boolean;
}): LogStreamState {
  const [state, setState] = useState<LogStreamState>(EMPTY_LOG_STREAM);

  useEffect(() => {
    if (!enabled) return;
    // eslint-disable-next-line react-hooks/set-state-in-effect -- reset buffer on stream (re)subscribe
    setState(EMPTY_LOG_STREAM);

    const buffer = createLogBuffer(setState);
    const path = `/api/v1/stream/processes/${processId}/logs?cmd=${cmd}&stream=${stream}`;
    const handle = openStream(path, {
      onEvent(name, data) {
        if (name === 'log.chunk') {
          // A reconnect resumes after the last chunk: its frame id is the end offset, which
          // openStream resends as `Last-Event-ID`, so every chunk continues the buffer.
          buffer.push((data as Partial<LogChunkFrame>).content ?? '');
        } else if (name === 'log.end') {
          buffer.end();
        }
      },
    });
    return () => {
      buffer.dispose();
      handle.close();
    };
  }, [processId, cmd, stream, enabled]);

  return state;
}

export interface LlmEventStreamState {
  events: LlmEvent[];
  ended: boolean;
  /** True once the buffer has dropped events past MAX_LLM_EVENTS. */
  truncated: boolean;
}

// CWE-400: caps the buffer, dropping the oldest entries past this size, so a
// flooding stream cannot exhaust the tab's memory. See ADR-0070.
export const MAX_LLM_EVENTS = 5000;

// CWE-400: one event can hold a multi-MiB payload, so the count cap alone does
// not bound memory; bound each event and the buffer total. See ADR-0070.
export const MAX_LLM_EVENT_CHARS = 64 * 1024;
export const MAX_LLM_BUFFER_CHARS = 16 * 1024 * 1024;

// CWE-400: the raw log is attacker-controlled too, so it gets the same pair of
// caps — one chunk, and the whole tail kept in the tab. See ADR-0047, ADR-0070.
export const MAX_LOG_CHUNK_CHARS = 256 * 1024;
export const MAX_LOG_BUFFER_CHARS = 4 * 1024 * 1024;

// CWE-400: the JSON tree parses whatever the raw view shows, so it parses at most
// this tail rather than the whole buffer. See ADR-0047, ADR-0070.
export const MAX_TREE_VIEW_CHARS = 1 * 1024 * 1024;

/** Shown when a view holds only a capped tail of the log or artifact. */
export const TRUNCATED_NOTE = 'truncated — download for the full output';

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

function transientNote(note: string): { event: LlmEvent; size: number } {
  const fallback: LlmEvent = { type: 'transient_error', message: note };
  return { event: fallback, size: JSON.stringify(fallback).length };
}

/**
 * CWE-20: a malformed frame can carry `event: null` or omit it; such an event has
 * no payload to bound and degrades to the transient-error note (ADR-0070).
 */
function shapedEvent(event: LlmEvent | null | undefined): LlmEvent | null {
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
function isRenderSafe(event: LlmEvent): boolean {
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

/** The attempt and `(lineOffset, eventIndex)` of the last accepted frame. */
interface FrameCursor {
  attempt: number;
  lineOffset: number;
  eventIndex: number;
}

/** A frame id's `cmd:attempt:lineOffset:eventIndex` parts, or null when it does not parse. */
function parseFrameId(id: string | undefined): FrameCursor | null {
  const parts = (id ?? '').split(':');
  if (parts.length !== 4) return null;
  const attempt = Number(parts[1]);
  const lineOffset = Number(parts[2]);
  const eventIndex = Number(parts[3]);
  if (!Number.isFinite(attempt) || !Number.isFinite(lineOffset) || !Number.isFinite(eventIndex)) return null;
  return { attempt, lineOffset, eventIndex };
}

/**
 * Moves the dedupe cursor past a frame's `cmd:attempt:lineOffset:eventIndex` id.
 * Returns null for a replayed frame, else whether it starts a newer attempt (reset);
 * an unparseable id keeps the frame and leaves the cursor.
 */
function advanceCursor(cursor: FrameCursor, id: string | undefined): boolean | null {
  const frame = parseFrameId(id);
  if (frame === null) return false;
  let resetBuffer = false;
  if (frame.attempt !== cursor.attempt) {
    cursor.attempt = frame.attempt;
    cursor.lineOffset = -1;
    cursor.eventIndex = -1;
    resetBuffer = true;
  }
  const isReplay =
    frame.lineOffset < cursor.lineOffset ||
    (frame.lineOffset === cursor.lineOffset && frame.eventIndex <= cursor.eventIndex);
  if (!resetBuffer && isReplay) return null;
  cursor.lineOffset = frame.lineOffset;
  cursor.eventIndex = frame.eventIndex;
  return resetBuffer;
}

/**
 * The buffered form of one `llm.event` frame's event: clipped by clipLlmEvent,
 * or the transient-error note when the event is absent or not render-safe.
 */
function frameEvent(frame: LlmStreamFrame | null | undefined): { event: LlmEvent; size: number } {
  // CWE-20: a null or absent event degrades to the
  // transient-error note instead of aborting onEvent (see shapedEvent).
  const shaped = shapedEvent(frame?.event);
  if (shaped === null) return transientNote('[malformed event]');
  // CWE-20: an event the renderer cannot safely
  // dereference degrades to the transient-error note (see isRenderSafe).
  const renderSafe = isRenderSafe(shaped) ? shaped : transientNote('[malformed event]').event;
  return clipLlmEvent(renderSafe);
}

interface LlmEventBuffer {
  /** Appends an event, evicting the oldest past MAX_LLM_EVENTS / MAX_LLM_BUFFER_CHARS. */
  push(event: LlmEvent, size: number): void;
  /** Empties the buffer for a newer attempt; the next push publishes it. */
  reset(): void;
  /** Marks the stream ended. */
  end(): void;
  /** Stops publishing and cancels a pending flush. */
  dispose(): void;
}

/** Mutable event buffer published through `publish` at most once per animation frame. */
function createLlmEventBuffer(publish: (state: LlmEventStreamState) => void): LlmEventBuffer {
  const buffer: LlmEvent[] = [];
  const sizes: number[] = [];
  let totalChars = 0;
  let truncated = false;
  let ended = false;

  const flush = () => {
    publish({ events: buffer.slice(), ended, truncated });
  };
  const frame = createFrameScheduler(flush);

  return {
    // CWE-400: the malformed-event note and a clipped event share this buffer, so
    // the eviction caps run for both arms (ADR-0070).
    push(event, size) {
      buffer.push(event);
      sizes.push(size);
      totalChars += size;
      while (buffer.length > MAX_LLM_EVENTS || totalChars > MAX_LLM_BUFFER_CHARS) {
        buffer.shift();
        totalChars -= sizes.shift() ?? 0;
        truncated = true;
      }
      frame.schedule();
    },
    reset() {
      buffer.length = 0;
      sizes.length = 0;
      totalChars = 0;
      truncated = false;
    },
    end() {
      ended = true;
      frame.schedule();
    },
    dispose() {
      frame.dispose();
    },
  };
}

/**
 * Tails `GET /llm-events?cmd=` for one command. A newer attempt resets the buffer;
 * a frame at or before the last `(lineOffset, eventIndex)` is a replay and dropped.
 * State publishes at most once per animation frame (CWE-400, ADR-0070).
 */
export function useLlmEventStream(processId: number, cmd: number, enabled: boolean): LlmEventStreamState {
  const [state, setState] = useState<LlmEventStreamState>({ events: [], ended: false, truncated: false });

  useEffect(() => {
    if (!enabled) return;
    // eslint-disable-next-line react-hooks/set-state-in-effect -- reset buffer on (re)subscribe
    setState({ events: [], ended: false, truncated: false });

    const cursor: FrameCursor = { attempt: -1, lineOffset: -1, eventIndex: -1 };
    const buffer = createLlmEventBuffer(setState);

    const path = `/api/v1/stream/processes/${processId}/llm-events?cmd=${cmd}`;
    const handle = openStream(path, {
      onEvent(name, data, id) {
        if (name === 'llm.event') {
          const resetBuffer = advanceCursor(cursor, id);
          if (resetBuffer === null) return;
          if (resetBuffer) buffer.reset();
          const { event, size } = frameEvent(data as LlmStreamFrame);
          buffer.push(event, size);
        } else if (name === 'llm.end') {
          buffer.end();
        }
      },
    });
    return () => {
      buffer.dispose();
      handle.close();
    };
  }, [processId, cmd, enabled]);

  return state;
}
