'use client';

import { useCallback, useEffect, useRef, useState } from 'react';
import { useQueryClient, type QueryClient } from '@tanstack/react-query';
import { openStream, type StreamHandle, type StreamState } from './sse';
import { queryKeys } from './queries';
import { useActiveInstanceId } from '@/lib/instances/use-instances';
import { clipLlmEvent, isRenderSafe, shapedEvent, transientNote } from './llm-clip';
import type {
  LlmEvent,
  LlmStreamFrame,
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
  const activeInstanceId = useActiveInstanceId();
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
  }, [processId, cmd, stream, enabled, activeInstanceId]);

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
export const MAX_LLM_BUFFER_CHARS = 16 * 1024 * 1024;

// Event clipping and its in-place size measurement live in ./llm-clip; only the
// per-event cap is re-exported here, so the stream's caps keep one home.
export { MAX_LLM_EVENT_CHARS } from './llm-clip';

// CWE-400: the raw log is attacker-controlled too, so it gets the same pair of
// caps — one chunk, and the whole tail kept in the tab. See ADR-0047, ADR-0070.
export const MAX_LOG_CHUNK_CHARS = 256 * 1024;
export const MAX_LOG_BUFFER_CHARS = 4 * 1024 * 1024;

// CWE-400: the JSON tree parses whatever the raw view shows, so it parses at most
// this tail rather than the whole buffer. See ADR-0047, ADR-0070.
export const MAX_TREE_VIEW_CHARS = 1 * 1024 * 1024;

/** Shown when a view holds only a capped tail of the log or artifact. */
export const TRUNCATED_NOTE = 'truncated — download for the full output';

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
  const activeInstanceId = useActiveInstanceId();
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
  }, [processId, cmd, enabled, activeInstanceId]);

  return state;
}
