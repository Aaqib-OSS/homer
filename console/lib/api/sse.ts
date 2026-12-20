import {
  fetchEventSource,
  EventStreamContentType,
  type EventSourceMessage,
} from '@microsoft/fetch-event-source';
import { appConfig } from '@/lib/config/app-config';
import { getActiveInstance, getInstance, type Instance } from '@/lib/instances/store';
import { CSRF_HEADER, homerApi } from './client';
import { notifyAuthExpired } from '@/lib/auth/auth-expired-bus';

/**
 * Lifecycle of one `openStream` stream. A 401 folds into `dead` as a terminal
 * outcome: `onStateChange` then reports `reconnectable: false`, because the
 * auth-expired flow owns the recovery.
 */
export type StreamState = 'open' | 'retrying' | 'dead';

export interface StreamHandle {
  close: () => void;
  reconnect: () => void;
}

export interface SseHandlers {
  onEvent: (name: string, data: unknown, id?: string) => void;
  onError?: (err: unknown) => void;
  onOpen?: () => void;
  onStateChange?: (state: StreamState, opts: { reconnectable: boolean }) => void;
}

// Retries back off up to MAX_ATTEMPTS, then give up: the library default retries
// forever and absorbs a 401 after token rotation, leaving a stale snapshot.
const BASE_DELAY_MS = 1000;
const MAX_DELAY_MS = 30_000;
const MAX_ATTEMPTS = 10;
// Reconnect, visibilitychange and online re-open at most this often; a trigger
// inside the window is dropped, not queued (ADR-0047).
const REARM_MIN_INTERVAL_MS = 5000;

class FatalSseError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'FatalSseError';
  }
}

interface StreamContext {
  handlers: SseHandlers;
  publish: (state: StreamState) => void;
  retry: { attempt: number };
  fatal: boolean;
  lastEventId: string | undefined;
}

// SSE GETs are session-authenticated too, so they must carry the CSRF header
// (ADR-0016); rebuilt per open for the bound instance so a rotated token is current.
function streamHeaders(instance: Instance, lastEventId: string | undefined): Record<string, string> {
  return {
    [CSRF_HEADER]: '1',
    ...homerApi.authorizationHeaderFor(instance),
    ...(lastEventId ? { 'last-event-id': lastEventId } : {}),
  };
}

// The instance an open stream is bound to, only while that id is still present
// and active; a switch or removal fails closed (CWE-522, ADR-0047).
function activeInstanceById(id: string): Instance | undefined {
  const instance = getInstance(id);
  return instance && getActiveInstance().id === id ? instance : undefined;
}

async function handleOpen(res: Response, ctx: StreamContext): Promise<void> {
  if (res.status === 401 && appConfig.auth.enabled) {
    notifyAuthExpired('sse-401');
    throw new FatalSseError('SSE 401 — token rotated or revoked');
  }
  const ct = res.headers.get('content-type');
  if (res.ok && ct && ct.includes(EventStreamContentType)) {
    ctx.retry.attempt = 0;
    ctx.publish('open');
    ctx.handlers.onOpen?.();
    return;
  }
  throw new Error(`SSE open failed: ${res.status} ${res.statusText}`);
}

function handleMessage(msg: EventSourceMessage, ctx: StreamContext): void {
  if (msg.id) ctx.lastEventId = msg.id;
  const name = msg.event || 'message';
  let parsed: unknown = msg.data;
  try {
    parsed = JSON.parse(msg.data);
  } catch {
    /* raw string */
  }
  ctx.handlers.onEvent(name, parsed, msg.id || undefined);
}

function handleError(err: unknown, ctx: StreamContext): number | void {
  // A FatalSseError from onopen (401) must stop retries before reaching the
  // caller's onError, which would see the internal signal instead of a logout.
  if (err instanceof FatalSseError) {
    ctx.fatal = true;
    ctx.publish('dead');
    throw err;
  }
  ctx.handlers.onError?.(err);
  ctx.retry.attempt += 1;
  if (ctx.retry.attempt > MAX_ATTEMPTS) {
    ctx.publish('dead');
    throw new Error(`SSE giving up after ${MAX_ATTEMPTS} retries`);
  }
  ctx.publish('retrying');
  return Math.min(BASE_DELAY_MS * 2 ** (ctx.retry.attempt - 1), MAX_DELAY_MS);
}

// Re-arm only while the tab is visible and the browser is online; returns the
// teardown that removes both listeners.
function armLifecycle(reconnect: () => void): () => void {
  const onVisibilityChange = () => {
    if (document.visibilityState === 'visible') reconnect();
  };
  const onOnline = () => reconnect();
  document.addEventListener('visibilitychange', onVisibilityChange);
  window.addEventListener('online', onOnline);
  return () => {
    document.removeEventListener('visibilitychange', onVisibilityChange);
    window.removeEventListener('online', onOnline);
  };
}

export function openStream(path: string, handlers: SseHandlers): StreamHandle {
  // A stream is bound to the instance it opened on; a switch or removal closes it
  // instead of sending one instance's URL with another's credentials (CWE-522, ADR-0047).
  const bound = getActiveInstance();
  const url = `${bound.baseUrl}${path}`;
  let controller: AbortController | null = null;
  let unarm: () => void = () => {};
  let state: StreamState = 'open';
  let closed = false;
  let lastOpenAt = 0;

  const publish = (next: StreamState) => {
    if (state === next) return;
    state = next;
    handlers.onStateChange?.(next, { reconnectable: !ctx.fatal });
  };

  const ctx: StreamContext = {
    handlers,
    publish,
    retry: { attempt: 0 },
    fatal: false,
    lastEventId: undefined,
  };

  const close = () => { closed = true; unarm(); controller?.abort(); };

  const connect = () => {
    const instance = activeInstanceById(bound.id);
    if (!instance) return close();
    controller = new AbortController();
    const { signal } = controller;
    ctx.retry.attempt = 0;
    void fetchEventSource(url, {
      headers: streamHeaders(instance, ctx.lastEventId),
      credentials: instance.mode === 'cookie' ? 'include' : undefined,
      signal,
      openWhenHidden: true,
      onopen: (res) => handleOpen(res, ctx),
      onmessage: (msg) => handleMessage(msg, ctx),
      onerror: (err) => handleError(err, ctx),
    }).catch(() => {
      // The library rejects only when onerror threw: the stream is already dead.
      if (signal.aborted) return;
      publish('dead');
    });
  };

  const reconnect = () => {
    if (closed || ctx.fatal || state !== 'dead') return;
    if (!activeInstanceById(bound.id)) return close();
    if (Date.now() - lastOpenAt < REARM_MIN_INTERVAL_MS) return;
    lastOpenAt = Date.now();
    controller?.abort();
    publish('retrying');
    connect();
  };

  unarm = armLifecycle(reconnect);
  lastOpenAt = Date.now();
  handlers.onStateChange?.('open', { reconnectable: true });
  connect();

  return { close, reconnect };
}
