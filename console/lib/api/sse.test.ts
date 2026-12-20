import { describe, it, expect, vi, afterEach, beforeEach } from 'vitest';

// Mock fetch-event-source before importing sse.ts; vi.hoisted defines the mock
// functions before vi.mock's hoisted call.
const { fetchEventSourceMock, notifyAuthExpiredMock, authHeaderMock, storeMock } = vi.hoisted(() => {
  const a = { id: 'a', label: 'Instance A', baseUrl: 'http://a.test', mode: 'cookie' as const };
  const b = { id: 'b', label: 'Instance B', baseUrl: 'http://b.test', mode: 'bearer' as const };
  return {
    fetchEventSourceMock: vi.fn(),
    notifyAuthExpiredMock: vi.fn(),
    authHeaderMock:
      vi.fn<(instance: { id: string; mode: 'cookie' | 'bearer' }) => Record<string, string>>(),
    storeMock: {
      a,
      b,
      instances: [a, b] as Array<{ id: string; label: string; baseUrl: string; mode: 'cookie' | 'bearer' }>,
      activeInstanceId: 'a',
    },
  };
});

vi.mock('@microsoft/fetch-event-source', () => ({
  fetchEventSource: fetchEventSourceMock,
  EventStreamContentType: 'text/event-stream',
}));

vi.mock('@/lib/config/app-config', () => ({
  appConfig: {
    api: { baseUrl: 'http://test' },
    auth: { enabled: true, tokenKey: 'tok' },
  },
}));

vi.mock('./client', () => ({
  homerApi: {
    authorizationHeaderFor: (instance: { id: string; mode: 'cookie' | 'bearer' }) =>
      authHeaderMock(instance),
  },
  CSRF_HEADER: 'X-Homer-CSRF',
}));

vi.mock('@/lib/auth/auth-expired-bus', () => ({
  notifyAuthExpired: (...args: unknown[]) => notifyAuthExpiredMock(...args),
}));

vi.mock('@/lib/instances/store', () => {
  const active = () =>
    storeMock.instances.find((i) => i.id === storeMock.activeInstanceId) ?? storeMock.instances[0];
  return {
    getActiveInstance: () => active(),
    getInstance: (id: string) => storeMock.instances.find((i) => i.id === id),
    activeBaseUrl: () => active().baseUrl,
  };
});

import { openStream, type SseHandlers, type StreamHandle, type StreamState } from './sse';

// Every stream a test opens is closed after it, so a leaked re-arm listener cannot
// open a connection for a later test.
const handles: StreamHandle[] = [];
function open(path: string, handlers: SseHandlers): StreamHandle {
  const handle = openStream(path, handlers);
  handles.push(handle);
  return handle;
}

// Minimal shape of the fetchEventSource opts our SUT installs. We
// only assert against the callbacks it wires up.
interface CapturedOpts {
  onopen: (res: Response) => Promise<void>;
  onerror: (err: unknown) => number | void;
  onmessage: (msg: { event: string; data: string; id: string }) => void;
  headers: Record<string, string>;
  credentials: RequestCredentials | undefined;
  signal: AbortSignal;
}

// Spends the retry budget on a captured connection so the stream ends `dead`.
function driveToDead(captured: CapturedOpts): void {
  const transient = new Error('boom');
  for (let i = 0; i < 10; i++) captured.onerror(transient);
  expect(() => captured.onerror(transient)).toThrow();
}

describe('openStream', () => {
  beforeEach(() => {
    fetchEventSourceMock.mockReset();
    notifyAuthExpiredMock.mockReset();
    authHeaderMock.mockReset().mockReturnValue({ Authorization: 'Bearer fake-bearer' });
    storeMock.instances = [storeMock.a, storeMock.b];
    storeMock.activeInstanceId = 'a';
  });

  afterEach(() => {
    for (const handle of handles.splice(0)) handle.close();
  });

  it('returns exponential backoff for transient errors, capped at 30000ms', async () => {
    let captured: CapturedOpts | undefined;
    fetchEventSourceMock.mockImplementation((_url, opts) => {
      captured = opts as CapturedOpts;
      return Promise.resolve();
    });
    open('/api/v1/stream/processes', { onEvent: () => {} });

    const transient = new Error('boom');
    // attempt counter is internal; calling onerror N times should
    // yield 1000, 2000, 4000, 8000, 16000, 30000, 30000, …
    const delays = Array.from({ length: 7 }, () => captured!.onerror(transient));
    expect(delays).toEqual([1000, 2000, 4000, 8000, 16000, 30000, 30000]);
  });

  it('throws (no retry) after max attempts', async () => {
    let captured: CapturedOpts | undefined;
    fetchEventSourceMock.mockImplementation((_url, opts) => {
      captured = opts as CapturedOpts;
      return Promise.resolve();
    });
    open('/api/v1/stream/processes', { onEvent: () => {} });
    const transient = new Error('boom');
    // First 10 calls return a delay; 11th must throw.
    for (let i = 0; i < 10; i++) captured!.onerror(transient);
    expect(() => captured!.onerror(transient)).toThrow();
  });

  it('fires notifyAuthExpired and throws on 401 in onopen', async () => {
    let captured: CapturedOpts | undefined;
    fetchEventSourceMock.mockImplementation((_url, opts) => {
      captured = opts as CapturedOpts;
      return Promise.resolve();
    });
    open('/api/v1/stream/processes', { onEvent: () => {} });

    const res401 = new Response(null, { status: 401, statusText: 'Unauthorized' });
    await expect(captured!.onopen(res401)).rejects.toThrow();
    expect(notifyAuthExpiredMock).toHaveBeenCalledWith('sse-401');
  });

  it('sends the X-Homer-CSRF header so cookie-mode SSE passes the guard (ADR-0016)', () => {
    let captured: CapturedOpts | undefined;
    fetchEventSourceMock.mockImplementation((_url, opts) => {
      captured = opts as CapturedOpts;
      return Promise.resolve();
    });
    open('/api/v1/stream/processes', { onEvent: () => {} });
    expect(captured!.headers['X-Homer-CSRF']).toBe('1');
  });

  it("carries the client's Authorization header", () => {
    let captured: CapturedOpts | undefined;
    fetchEventSourceMock.mockImplementation((_url, opts) => {
      captured = opts as CapturedOpts;
      return Promise.resolve();
    });
    open('/api/v1/stream/processes', { onEvent: () => {} });
    expect(captured!.headers['Authorization']).toBe('Bearer fake-bearer');
  });

  it('opens normally for valid event-stream', async () => {
    const onOpen = vi.fn();
    let captured: CapturedOpts | undefined;
    fetchEventSourceMock.mockImplementation((_url, opts) => {
      captured = opts as CapturedOpts;
      return Promise.resolve();
    });
    open('/api/v1/stream/processes', { onEvent: () => {}, onOpen });

    const okRes = new Response(null, {
      status: 200,
      headers: { 'content-type': 'text/event-stream' },
    });
    await captured!.onopen(okRes);
    expect(onOpen).toHaveBeenCalled();
    expect(notifyAuthExpiredMock).not.toHaveBeenCalled();
  });

  it('a failed onopen (500 or wrong content type) never reports open', async () => {
    const onOpen = vi.fn();
    const states: StreamState[] = [];
    let captured: CapturedOpts | undefined;
    fetchEventSourceMock.mockImplementation((_url, opts) => {
      captured = opts as CapturedOpts;
      return Promise.resolve();
    });
    open('/api/v1/stream/processes', { onEvent: () => {}, onOpen, onStateChange: (s) => states.push(s) });

    // The library routes a throwing onopen into onerror, then rejects the promise.
    // Unlike a 401, a failed open retries: onerror answers with a backoff delay.
    for (const res of [
      new Response(null, { status: 500, statusText: 'Internal Server Error' }),
      new Response(null, { status: 200, headers: { 'content-type': 'text/html' } }),
    ]) {
      const err = await captured!.onopen(res).catch((e: unknown) => e);
      expect(typeof captured!.onerror(err)).toBe('number');
    }
    expect(onOpen).not.toHaveBeenCalled();

    // Both failures spend retry attempts: the stream rides out as retrying, then dead.
    const transient = new Error('boom');
    for (let i = 0; i < 8; i++) captured!.onerror(transient);
    expect(() => captured!.onerror(transient)).toThrow();
    expect(states).toEqual(['open', 'retrying', 'dead']);
  });

  it('parses JSON event data and falls back to the raw string', () => {
    const onEvent = vi.fn();
    let captured: CapturedOpts | undefined;
    fetchEventSourceMock.mockImplementation((_url, opts) => {
      captured = opts as CapturedOpts;
      return Promise.resolve();
    });
    open('/api/v1/stream/processes', { onEvent });

    captured!.onmessage({ event: 'process.status', data: '{"id":3}', id: '17' });
    captured!.onmessage({ event: '', data: 'not json', id: '' });
    expect(onEvent).toHaveBeenNthCalledWith(1, 'process.status', { id: 3 }, '17');
    expect(onEvent).toHaveBeenNthCalledWith(2, 'message', 'not json', undefined);
  });

  it('reports open → retrying → dead as the retry budget is spent', () => {
    const changes: { state: StreamState; reconnectable: boolean }[] = [];
    let captured: CapturedOpts | undefined;
    fetchEventSourceMock.mockImplementation((_url, opts) => {
      captured = opts as CapturedOpts;
      return Promise.resolve();
    });
    open('/api/v1/stream/processes', {
      onEvent: () => {},
      onStateChange: (s, opts) => changes.push({ state: s, reconnectable: opts.reconnectable }),
    });

    expect(changes).toEqual([{ state: 'open', reconnectable: true }]);
    const transient = new Error('boom');
    for (let i = 0; i < 10; i++) captured!.onerror(transient);
    expect(changes).toEqual([
      { state: 'open', reconnectable: true },
      { state: 'retrying', reconnectable: true },
    ]);
    expect(() => captured!.onerror(transient)).toThrow();
    expect(changes).toEqual([
      { state: 'open', reconnectable: true },
      { state: 'retrying', reconnectable: true },
      { state: 'dead', reconnectable: true },
    ]);
  });

  it('handles the rejected fetchEventSource promise instead of leaving it unhandled', async () => {
    const onUnhandled = vi.fn();
    process.on('unhandledRejection', onUnhandled);
    try {
      fetchEventSourceMock.mockImplementation(() => Promise.reject(new Error('SSE giving up after 10 retries')));
      const states: StreamState[] = [];
      open('/api/v1/stream/processes', { onEvent: () => {}, onStateChange: (s) => states.push(s) });

      await new Promise((resolve) => setTimeout(resolve, 0));

      expect(states).toEqual(['open', 'dead']);
      expect(onUnhandled).not.toHaveBeenCalled();
    } finally {
      process.off('unhandledRejection', onUnhandled);
    }
  });

  it('reconnect from dead opens one connection, aborts the old controller and leaves dead behind', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      const opts: CapturedOpts[] = [];
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      const states: StreamState[] = [];
      const handle = open('/api/v1/stream/processes', { onEvent: () => {}, onStateChange: (s) => states.push(s) });
      driveToDead(opts[0]);

      vi.setSystemTime(Date.now() + 5000);
      handle.reconnect();

      expect(fetchEventSourceMock).toHaveBeenCalledTimes(2);
      expect(opts[0].signal.aborted).toBe(true);
      expect(states.at(-1)).toBe('retrying');
    } finally {
      vi.useRealTimers();
    }
  });

  it('a successful open after a reconnect returns the stream to open', async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      const opts: CapturedOpts[] = [];
      const onOpen = vi.fn();
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      const states: StreamState[] = [];
      const handle = open('/api/v1/stream/processes', { onEvent: () => {}, onOpen, onStateChange: (s) => states.push(s) });
      driveToDead(opts[0]);

      vi.setSystemTime(Date.now() + 5000);
      handle.reconnect();
      const okRes = new Response(null, {
        status: 200,
        headers: { 'content-type': 'text/event-stream' },
      });
      await opts[1].onopen(okRes);

      expect(states.at(-1)).toBe('open');
      expect(onOpen).toHaveBeenCalled();
    } finally {
      vi.useRealTimers();
    }
  });

  it('sheds a Reconnect click storm: only the first of twenty opens a connection', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      const opts: CapturedOpts[] = [];
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      const handle = open('/api/v1/stream/processes', { onEvent: () => {} });
      driveToDead(opts[0]);
      vi.setSystemTime(Date.now() + 5000);

      for (let i = 0; i < 20; i++) handle.reconnect();

      expect(fetchEventSourceMock).toHaveBeenCalledTimes(2);
    } finally {
      vi.useRealTimers();
    }
  });

  it('ignores Reconnect, visibilitychange and online while the stream is open or retrying', () => {
    const opts: CapturedOpts[] = [];
    fetchEventSourceMock.mockImplementation((_url, o) => {
      opts.push(o as CapturedOpts);
      return Promise.resolve();
    });
    const handle = open('/api/v1/stream/processes', { onEvent: () => {} });

    document.dispatchEvent(new Event('visibilitychange'));
    window.dispatchEvent(new Event('online'));
    handle.reconnect();
    expect(fetchEventSourceMock).toHaveBeenCalledTimes(1);

    opts[0].onerror(new Error('boom'));
    document.dispatchEvent(new Event('visibilitychange'));
    window.dispatchEvent(new Event('online'));
    handle.reconnect();
    expect(fetchEventSourceMock).toHaveBeenCalledTimes(1);
  });

  it('drops re-arm triggers inside the minimum interval instead of deferring them', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      const opts: CapturedOpts[] = [];
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      const handle = open('/api/v1/stream/processes', { onEvent: () => {} });
      driveToDead(opts[0]);

      document.dispatchEvent(new Event('visibilitychange'));
      window.dispatchEvent(new Event('online'));
      handle.reconnect();
      expect(fetchEventSourceMock).toHaveBeenCalledTimes(1);

      vi.setSystemTime(Date.now() + 5000);
      document.dispatchEvent(new Event('visibilitychange'));
      expect(fetchEventSourceMock).toHaveBeenCalledTimes(2);
    } finally {
      vi.useRealTimers();
    }
  });

  it('online re-arms a dead stream outside the minimum interval while the tab is visible', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible');
    try {
      const opts: CapturedOpts[] = [];
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      open('/api/v1/stream/processes', { onEvent: () => {} });
      driveToDead(opts[0]);

      vi.setSystemTime(Date.now() + 60_000);
      window.dispatchEvent(new Event('online'));

      expect(fetchEventSourceMock).toHaveBeenCalledTimes(2);
    } finally {
      visibility.mockRestore();
      vi.useRealTimers();
    }
  });

  it('a hidden tab does not re-arm on visibilitychange', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('hidden');
    try {
      const opts: CapturedOpts[] = [];
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      open('/api/v1/stream/processes', { onEvent: () => {} });
      driveToDead(opts[0]);

      vi.setSystemTime(Date.now() + 60_000);
      document.dispatchEvent(new Event('visibilitychange'));

      expect(fetchEventSourceMock).toHaveBeenCalledTimes(1);
    } finally {
      visibility.mockRestore();
      vi.useRealTimers();
    }
  });

  it('a re-armed stream that fails again ends dead after the budget, with no auto-loop', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      const opts: CapturedOpts[] = [];
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      const states: StreamState[] = [];
      const handle = open('/api/v1/stream/processes', { onEvent: () => {}, onStateChange: (s) => states.push(s) });
      driveToDead(opts[0]);
      vi.setSystemTime(Date.now() + 5000);
      handle.reconnect();

      driveToDead(opts[1]);
      expect(states.at(-1)).toBe('dead');
      vi.setSystemTime(Date.now() + 60_000);
      expect(fetchEventSourceMock).toHaveBeenCalledTimes(2);
    } finally {
      vi.useRealTimers();
    }
  });

  it('removes the re-arm listeners on close, so later events open nothing', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    const removeDoc = vi.spyOn(document, 'removeEventListener');
    const removeWin = vi.spyOn(window, 'removeEventListener');
    try {
      const opts: CapturedOpts[] = [];
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      const handle = open('/api/v1/stream/processes', { onEvent: () => {} });
      driveToDead(opts[0]);
      vi.setSystemTime(Date.now() + 5000);

      handle.close();

      expect(removeDoc).toHaveBeenCalledWith('visibilitychange', expect.any(Function));
      expect(removeWin).toHaveBeenCalledWith('online', expect.any(Function));
      document.dispatchEvent(new Event('visibilitychange'));
      window.dispatchEvent(new Event('online'));
      handle.reconnect();
      expect(fetchEventSourceMock).toHaveBeenCalledTimes(1);
    } finally {
      removeDoc.mockRestore();
      removeWin.mockRestore();
      vi.useRealTimers();
    }
  });

  it('a 401 ends dead and is never re-armed by Reconnect, visibility or online', async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      const opts: CapturedOpts[] = [];
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      const changes: { state: StreamState; reconnectable: boolean }[] = [];
      const handle = open('/api/v1/stream/processes', {
        onEvent: () => {},
        onStateChange: (s, opts) => changes.push({ state: s, reconnectable: opts.reconnectable }),
      });

      const res401 = new Response(null, { status: 401, statusText: 'Unauthorized' });
      // The library routes a throwing onopen into onerror, then rejects the promise.
      const fatal = await opts[0].onopen(res401).catch((err: unknown) => err);
      expect(() => opts[0].onerror(fatal)).toThrow();

      expect(notifyAuthExpiredMock).toHaveBeenCalledWith('sse-401');
      expect(changes).toEqual([
        { state: 'open', reconnectable: true },
        { state: 'dead', reconnectable: false },
      ]);

      vi.setSystemTime(Date.now() + 60_000);
      handle.reconnect();
      document.dispatchEvent(new Event('visibilitychange'));
      window.dispatchEvent(new Event('online'));
      expect(fetchEventSourceMock).toHaveBeenCalledTimes(1);
    } finally {
      vi.useRealTimers();
    }
  });

  it('never logs the caught error, which can embed the URL or a token', () => {
    const spies = (['log', 'warn', 'error', 'info', 'debug'] as const).map((m) => vi.spyOn(console, m));
    try {
      let captured: CapturedOpts | undefined;
      fetchEventSourceMock.mockImplementation((_url, o) => {
        captured = o as CapturedOpts;
        return Promise.resolve();
      });
      open('/api/v1/stream/processes', { onEvent: () => {} });
      const transient = new Error('failed at http://test/x?token=secret-token');
      for (let i = 0; i < 11; i++) {
        try {
          captured!.onerror(transient);
        } catch {
          /* the give-up throw */
        }
      }
      for (const spy of spies) expect(spy).not.toHaveBeenCalled();
    } finally {
      spies.forEach((spy) => spy.mockRestore());
    }
  });

  it('re-opens a dead stream with a fresh token and the last event id', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      const opts: CapturedOpts[] = [];
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      const handle = open('/api/v1/stream/processes/1/logs?cmd=0&stream=out', { onEvent: () => {} });
      opts[0].onmessage({ event: 'log.chunk', data: '{}', id: '5' });
      driveToDead(opts[0]);

      authHeaderMock.mockReturnValue({ Authorization: 'Bearer rotated' });
      vi.setSystemTime(Date.now() + 5000);
      handle.reconnect();

      expect(opts[1].headers['Authorization']).toBe('Bearer rotated');
      expect(opts[1].headers['X-Homer-CSRF']).toBe('1');
      expect(opts[1].headers['last-event-id']).toBe('5');
      // Cookie mode survives the rebuild of the whole opts object on re-open.
      expect(opts[0].credentials).toBe('include');
      expect(opts[1].credentials).toBe('include');
    } finally {
      vi.useRealTimers();
    }
  });

  it('sends no credentials in bearer mode, on the first open or a reconnect', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      storeMock.activeInstanceId = 'b';
      const opts: CapturedOpts[] = [];
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      const handle = open('/api/v1/stream/processes', { onEvent: () => {} });
      driveToDead(opts[0]);
      vi.setSystemTime(Date.now() + 5000);
      handle.reconnect();

      expect(opts[0].credentials).toBeUndefined();
      expect(opts[1].credentials).toBeUndefined();
    } finally {
      vi.useRealTimers();
    }
  });

  it("CWE-522 a dead stream opened against A is not re-opened with B's token after the active instance switches to B", () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible');
    try {
      const opts: CapturedOpts[] = [];
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      const handle = open('/api/v1/stream/processes', { onEvent: () => {} });
      driveToDead(opts[0]);
      authHeaderMock.mockReturnValue({ Authorization: 'Bearer fake-b-token' });

      storeMock.activeInstanceId = 'b';
      vi.setSystemTime(Date.now() + 60_000);
      handle.reconnect();
      document.dispatchEvent(new Event('visibilitychange'));
      window.dispatchEvent(new Event('online'));

      expect(fetchEventSourceMock).toHaveBeenCalledTimes(1);
    } finally {
      visibility.mockRestore();
      vi.useRealTimers();
    }
  });

  it("a stream never pairs one instance's URL with another instance's credentials mode", () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      authHeaderMock.mockImplementation((instance: { id: string }) => ({
        Authorization: `Bearer ${instance.id}-token`,
      }));
      const opts: CapturedOpts[] = [];
      const calls: {
        url: string;
        headers: Record<string, string>;
        credentials: RequestCredentials | undefined;
      }[] = [];
      fetchEventSourceMock.mockImplementation((url: string, o) => {
        const captured = o as CapturedOpts;
        opts.push(captured);
        calls.push({ url, headers: captured.headers, credentials: captured.credentials });
        return Promise.resolve();
      });

      const onA = open('/api/v1/stream/processes', { onEvent: () => {} });
      storeMock.activeInstanceId = 'b';
      const onB = open('/api/v1/stream/processes', { onEvent: () => {} });
      driveToDead(opts[0]);
      driveToDead(opts[1]);

      vi.setSystemTime(Date.now() + 60_000);
      onA.reconnect();
      onB.reconnect();

      expect(calls.map((c) => c.url)).toEqual([
        'http://a.test/api/v1/stream/processes',
        'http://b.test/api/v1/stream/processes',
        'http://b.test/api/v1/stream/processes',
      ]);
      for (const call of calls) {
        if (call.url.startsWith('http://a.test/')) {
          expect(call.credentials).toBe('include');
          expect(call.headers['Authorization']).toBe('Bearer a-token');
        } else {
          expect(call.credentials).toBeUndefined();
          expect(call.headers['Authorization']).toBe('Bearer b-token');
        }
      }
    } finally {
      vi.useRealTimers();
    }
  });

  it('a reconnect re-reads the bound instance by id, so a cookie-to-bearer rotation re-opens in bearer mode', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      authHeaderMock.mockImplementation((instance: {
        id: string;
        mode: 'cookie' | 'bearer';
      }): Record<string, string> =>
        instance.mode === 'bearer' ? { Authorization: `Bearer ${instance.id}-rotated` } : {},
      );
      const opts: CapturedOpts[] = [];
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      const handle = open('/api/v1/stream/processes', { onEvent: () => {} });
      expect(opts[0].credentials).toBe('include');
      driveToDead(opts[0]);

      // The login screen can upsert the active id with a flipped mode while the
      // stream stays open: same id, a different object than the one captured at open.
      storeMock.instances = [{ ...storeMock.a, mode: 'bearer' }, storeMock.b];
      vi.setSystemTime(Date.now() + 60_000);
      handle.reconnect();

      expect(opts[1].credentials).toBeUndefined();
      expect(opts[1].headers['Authorization']).toBe('Bearer a-rotated');
    } finally {
      vi.useRealTimers();
    }
  });

  it('a reconnect re-reads the bound instance by id, so a bearer-to-cookie rotation re-opens in cookie mode', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      storeMock.activeInstanceId = 'b';
      authHeaderMock.mockImplementation((instance: {
        id: string;
        mode: 'cookie' | 'bearer';
      }): Record<string, string> =>
        instance.mode === 'bearer' ? { Authorization: `Bearer ${instance.id}-rotated` } : {},
      );
      const opts: CapturedOpts[] = [];
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      const handle = open('/api/v1/stream/processes', { onEvent: () => {} });
      expect(opts[0].credentials).toBeUndefined();
      driveToDead(opts[0]);

      storeMock.instances = [storeMock.a, { ...storeMock.b, mode: 'cookie' }];
      vi.setSystemTime(Date.now() + 60_000);
      handle.reconnect();

      expect(opts[1].credentials).toBe('include');
      expect(opts[1].headers['Authorization']).toBeUndefined();
    } finally {
      vi.useRealTimers();
    }
  });

  it('a stream whose instance was removed is closed with no request', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    try {
      const opts: CapturedOpts[] = [];
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      const handle = open('/api/v1/stream/processes', { onEvent: () => {} });
      driveToDead(opts[0]);
      storeMock.instances = storeMock.instances.filter((i) => i.id !== 'a');
      storeMock.activeInstanceId = 'b';

      vi.setSystemTime(Date.now() + 60_000);
      handle.reconnect();
      window.dispatchEvent(new Event('online'));

      expect(fetchEventSourceMock).toHaveBeenCalledTimes(1);
    } finally {
      vi.useRealTimers();
    }
  });

  it('a stream closed by an instance switch does not re-open on later online events', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    const removeDoc = vi.spyOn(document, 'removeEventListener');
    const removeWin = vi.spyOn(window, 'removeEventListener');
    try {
      const opts: CapturedOpts[] = [];
      fetchEventSourceMock.mockImplementation((_url, o) => {
        opts.push(o as CapturedOpts);
        return Promise.resolve();
      });
      open('/api/v1/stream/processes', { onEvent: () => {} });
      driveToDead(opts[0]);
      storeMock.activeInstanceId = 'b';

      vi.setSystemTime(Date.now() + 60_000);
      window.dispatchEvent(new Event('online'));

      expect(removeDoc).toHaveBeenCalledWith('visibilitychange', expect.any(Function));
      expect(removeWin).toHaveBeenCalledWith('online', expect.any(Function));

      vi.setSystemTime(Date.now() + 60_000);
      window.dispatchEvent(new Event('online'));
      document.dispatchEvent(new Event('visibilitychange'));
      expect(fetchEventSourceMock).toHaveBeenCalledTimes(1);
    } finally {
      removeDoc.mockRestore();
      removeWin.mockRestore();
      vi.useRealTimers();
    }
  });
});
