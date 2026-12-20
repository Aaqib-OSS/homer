import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { render, renderHook, act } from '@testing-library/react';
import fc from 'fast-check';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';

// Capture the handlers passed to openStream so the test can drive
// log.chunk / log.end events synchronously.
const { openStreamMock } = vi.hoisted(() => ({
  openStreamMock: vi.fn(),
}));

vi.mock('./sse', () => ({
  openStream: (...args: unknown[]) => openStreamMock(...args),
}));

const activeInstance = vi.hoisted(() => ({ id: 'a' }));
vi.mock('@/lib/instances/use-instances', () => ({
  useActiveInstanceId: () => activeInstance.id,
}));

import {
  useAgentReloadStream,
  useProcessLogStream,
  useProcessStatusStream,
  cappedTail,
  MAX_LOG_BUFFER_CHARS,
  MAX_LOG_CHUNK_CHARS,
  type LogStreamState,
} from './streams';
import type { StreamState } from './sse';
import { queryKeys } from './queries';
import { renderWithProviders } from '@/test/render';

describe('useProcessStatusStream', () => {
  // Animation frames run only when a test calls nextFrame, so a test decides which
  // events share a frame.
  const frames = new Map<number, FrameRequestCallback>();
  let lastFrameId = 0;
  const nextFrame = () =>
    act(() => {
      const due = [...frames.values()];
      frames.clear();
      due.forEach((cb) => cb(0));
    });
  // The callbacks scheduled but not yet run — what a browser would call on the next
  // tick, whether or not the component is still mounted.
  const pendingFrames = () => [...frames.values()];
  // The ids of those frames, so a test can name the one a cleanup must cancel.
  const pendingFrameIds = () => [...frames.keys()];
  const cancelAnimationFrameMock = vi.fn((id: number) => frames.delete(id));

  beforeEach(() => {
    openStreamMock.mockReset();
    cancelAnimationFrameMock.mockClear();
    frames.clear();
    activeInstance.id = 'a';
    vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => {
      frames.set(++lastFrameId, cb);
      return lastFrameId;
    });
    vi.stubGlobal('cancelAnimationFrame', cancelAnimationFrameMock);
  });
  afterEach(() => vi.unstubAllGlobals());

  function StatusHarness() {
    useProcessStatusStream();
    return null;
  }

  it('invalidates the process artifact content when its status changes', () => {
    let captured: { onEvent: (n: string, d: unknown) => void } | undefined;
    openStreamMock.mockImplementation((_p: string, h: { onEvent: (n: string, d: unknown) => void }) => {
      captured = h;
      return { close: () => {}, reconnect: () => {} };
    });
    const qc = new QueryClient();
    const invalidate = vi.spyOn(qc, 'invalidateQueries');
    renderWithProviders(<StatusHarness />, { client: qc });
    if (!captured) throw new Error('openStream not called');

    act(() => captured!.onEvent('process.status', { processId: 7 }));
    nextFrame();

    // The artifact snapshot for the finished process must be invalidated so a
    // dialog showing it leaves "streaming" mode (clears the stale Live badge).
    expect(invalidate).toHaveBeenCalledWith({ queryKey: ['artifact-content', 7] });
  });

  function mountWithSpy() {
    let captured: { onEvent: (n: string, d: unknown) => void } | undefined;
    const close = vi.fn();
    openStreamMock.mockImplementation((_p: string, h: { onEvent: (n: string, d: unknown) => void }) => {
      captured = h;
      return { close, reconnect: () => {} };
    });
    const qc = new QueryClient();
    const invalidate = vi.spyOn(qc, 'invalidateQueries');
    const { unmount } = renderWithProviders(<StatusHarness />, { client: qc });
    if (!captured) throw new Error('openStream not called');
    const keys = () => invalidate.mock.calls.map((c) => c[0]?.queryKey);
    return {
      emit: (name: string, data: unknown) => act(() => captured!.onEvent(name, data)),
      keys,
      count: (key: readonly unknown[]) => keys().filter((k) => JSON.stringify(k) === JSON.stringify(key)).length,
      unmount,
      close,
    };
  }

  it('coalesces process events within one frame into one invalidation per query', () => {
    const { emit, keys, count } = mountWithSpy();

    emit('process.status', { processId: 7, status: 'WORKING' });
    emit('process.cmd', { processId: 7 });
    emit('process.status', { processId: 8, status: 'WORKING' });
    // The burst is collected, not invalidated event by event.
    expect(keys()).toEqual([]);

    nextFrame();

    expect(count(['processes'])).toBe(1);
    expect(count(['process', 7])).toBe(1);
    expect(count(['process', 8])).toBe(1);
    expect(count(['artifact-content', 7])).toBe(1);
    expect(count(['artifact-content', 8])).toBe(1);
    expect(count(['flow-summary'])).toBe(1);
  });

  it('invalidates once per frame for events in separate frames, so the last event is never dropped', () => {
    const { emit, count } = mountWithSpy();

    emit('process.status', { processId: 7, status: 'WORKING' });
    nextFrame();
    emit('process.status', { processId: 7, status: 'FINISHED' });
    nextFrame();

    expect(count(['processes'])).toBe(2);
    expect(count(['process', 7])).toBe(2);
    expect(count(['artifact-content', 7])).toBe(2);
  });

  it('cancels a pending flush on unmount', () => {
    const { emit, keys, unmount } = mountWithSpy();

    emit('process.status', { processId: 7, status: 'WORKING' });
    unmount();
    nextFrame();

    expect(keys()).toEqual([]);
    expect(frames.size).toBe(0);
  });

  it('cancels the pending frame and closes the stream on unmount', () => {
    const { emit, unmount, close } = mountWithSpy();

    emit('process.status', { processId: 7, status: 'WORKING' });
    const [pendingId] = pendingFrameIds();

    unmount();

    // The scheduled flush is cancelled by its own id and the subscription torn
    // down, so a hidden tab keeps no frame callback against a closed stream.
    expect(cancelAnimationFrameMock).toHaveBeenCalledWith(pendingId);
    expect(frames.size).toBe(0);
    expect(close).toHaveBeenCalledTimes(1);
  });

  it('question events invalidate question + process views', () => {
    const { emit, keys } = mountWithSpy();

    emit('question.asked', { processId: 7, questionId: 'q-1', agentName: 'a' });

    expect(keys()).toContainEqual(['questions']);
    expect(keys()).toContainEqual(['processes']);
    expect(keys()).toContainEqual(['process', 7]);
  });

  it('question.expired invalidates question + process views', () => {
    const { emit, keys } = mountWithSpy();

    emit('question.expired', { processId: 7, questionId: 'q-1' });

    expect(keys()).toContainEqual(['questions']);
    expect(keys()).toContainEqual(['processes']);
    expect(keys()).toContainEqual(['process', 7]);
  });

  it.each(['message.queued', 'message.delivered', 'message.undelivered'])(
    '%s invalidates only that run\'s messages',
    (name) => {
      const { emit, keys } = mountWithSpy();

      emit(name, { processId: 7, messageId: 'm-1' });

      expect(keys()).toEqual([['run-messages', 7]]);
    },
  );

  it('a process.status event leaves question views alone (expiry has its own event)', () => {
    const { emit, keys } = mountWithSpy();

    emit('process.status', { processId: 7, status: 'KILLED' });
    nextFrame();

    expect(keys()).toContainEqual(['processes']);
    expect(keys()).not.toContainEqual(['questions']);
  });

  it('a process event refetches only the flow summaries it is about', () => {
    let captured: { onEvent: (n: string, d: unknown) => void } | undefined;
    openStreamMock.mockImplementation((_p: string, h: { onEvent: (n: string, d: unknown) => void }) => {
      captured = h;
      return { close: () => {}, reconnect: () => {} };
    });
    const qc = new QueryClient();
    const flow = (id: number) => ({ processes: [{ id }], total: 1, offset: 0, limit: 100 });
    qc.setQueryData(['flow-summary', 1], flow(11));
    qc.setQueryData(['flow-summary', 2], flow(21));
    qc.setQueryData(['flow-summary', 3], { processes: [], total: 0, offset: 0, limit: 100 });
    renderWithProviders(<StatusHarness />, { client: qc });
    const invalidated = (root: number) => qc.getQueryState(['flow-summary', root])?.isInvalidated;

    // A run the summary already lists.
    act(() => captured!.onEvent('process.cmd', { processId: 21 }));
    nextFrame();
    expect([invalidated(1), invalidated(2), invalidated(3)]).toEqual([false, true, false]);

    // The root itself, whose summary lists only its descendants.
    act(() => captured!.onEvent('question.asked', { processId: 3, questionId: 'q-1', agentName: 'a' }));
    expect([invalidated(1), invalidated(3)]).toEqual([false, true]);
  });

  it('leaves a flow summary that holds no data yet alone (the predicate reads it optionally)', () => {
    let captured: { onEvent: (n: string, d: unknown) => void } | undefined;
    openStreamMock.mockImplementation((_p: string, h: { onEvent: (n: string, d: unknown) => void }) => {
      captured = h;
      return { close: () => {}, reconnect: () => {} };
    });
    const qc = new QueryClient();
    // A summary the list mounted but whose first fetch has not resolved: it is in
    // the cache with no data, so the predicate must not dereference it.
    qc.getQueryCache().build(qc, { queryKey: queryKeys.flowSummary(9) });
    renderWithProviders(<StatusHarness />, { client: qc });
    if (!captured) throw new Error('openStream not called');

    act(() => captured!.onEvent('process.cmd', { processId: 11 }));
    nextFrame();

    expect(qc.getQueryState(queryKeys.flowSummary(9))?.isInvalidated).toBe(false);
  });

  it('flushes nothing when the scheduled frame runs after unmount', () => {
    const { emit, keys, unmount } = mountWithSpy();

    emit('process.status', { processId: 7, status: 'WORKING' });
    // The cleanup cancels the frame, but the browser may still hand the callback over.
    const scheduled = pendingFrames();
    expect(scheduled).toHaveLength(1);
    unmount();
    act(() => scheduled.forEach((cb) => cb(0)));

    expect(keys()).toEqual([]);
  });

  it('does not replay the previous frame\'s processes when a frame holds none', () => {
    const { emit, count } = mountWithSpy();

    emit('process.status', { processId: 1, status: 'WORKING' });
    nextFrame();
    expect(count(queryKeys.process(1))).toBe(1);

    // An event with no numeric processId still refreshes the list, but the ids the
    // previous frame collected are spent and not refetched.
    emit('process.status', { status: 'WORKING' });
    nextFrame();

    expect(count(queryKeys.allProcesses())).toBe(2);
    expect(count(queryKeys.process(1))).toBe(1);
    expect(count(queryKeys.artifactContentByProcess(1))).toBe(1);
  });

  it('a frame with no numeric process id refreshes only the list, not the flow summaries', () => {
    const { emit, keys } = mountWithSpy();

    emit('process.status', { status: 'WORKING' });
    nextFrame();

    // Nothing per-process to invalidate, so the flush stops before it would ask
    // any flow summary — the summaries ride their own poll instead.
    expect(keys()).toEqual([queryKeys.allProcesses()]);
  });

  it('a null payload (data: null) is taken without throwing by every frame class', () => {
    const { emit, keys, count } = mountWithSpy();

    // sse.ts delivers `null` for a literal `null` data frame, so the `?.` guards
    // must hold for null too.
    emit('process.status', null);
    nextFrame();
    // The blanket flush still runs, but no process id rides it — the list only.
    expect(count(queryKeys.allProcesses())).toBe(1);
    expect(keys()).toEqual([queryKeys.allProcesses()]);

    emit('message.queued', null);
    // No processId → no run-messages query to name.
    expect(keys()).toEqual([queryKeys.allProcesses()]);

    emit('question.asked', null);
    // The question and list invalidations are unconditional; nothing
    // per-process rides along.
    expect(keys()).toEqual([queryKeys.allProcesses(), queryKeys.allQuestions(), queryKeys.allProcesses()]);
    expect(count(queryKeys.process(7))).toBe(0);
    expect(count(queryKeys.allFlowSummaries())).toBe(0);
  });

  it('subscribes to the process status stream URL', () => {
    openStreamMock.mockReturnValue({ close: () => {}, reconnect: () => {} });
    renderWithProviders(<StatusHarness />);

    expect(openStreamMock.mock.calls[0][0]).toBe('/api/v1/stream/processes');
  });

  function renderStatusHook() {
    const client = new QueryClient();
    const wrapper = ({ children }: { children: React.ReactNode }) => (
      <QueryClientProvider client={client}>{children}</QueryClientProvider>
    );
    return renderHook(() => useProcessStatusStream(), { wrapper });
  }

  it('exposes the stream state reported through onStateChange', () => {
    let captured:
      | { onStateChange?: (s: StreamState, opts: { reconnectable: boolean }) => void }
      | undefined;
    openStreamMock.mockImplementation(
      (_p: string, h: { onStateChange?: (s: StreamState, opts: { reconnectable: boolean }) => void }) => {
        captured = h;
        return { close: () => {}, reconnect: () => {} };
      },
    );
    const { result } = renderStatusHook();

    expect(result.current.state).toBe('open');
    act(() => captured!.onStateChange?.('retrying', { reconnectable: true }));
    expect(result.current.state).toBe('retrying');
    act(() => captured!.onStateChange?.('dead', { reconnectable: true }));
    expect(result.current.state).toBe('dead');
    expect(result.current.reconnectable).toBe(true);
  });

  it('exposes a 401-dead stream as not reconnectable, so the banner drops the button', () => {
    let captured:
      | { onStateChange?: (s: StreamState, opts: { reconnectable: boolean }) => void }
      | undefined;
    openStreamMock.mockImplementation(
      (_p: string, h: { onStateChange?: (s: StreamState, opts: { reconnectable: boolean }) => void }) => {
        captured = h;
        return { close: () => {}, reconnect: () => {} };
      },
    );
    const { result } = renderStatusHook();

    act(() => captured!.onStateChange?.('dead', { reconnectable: false }));

    expect(result.current.state).toBe('dead');
    expect(result.current.reconnectable).toBe(false);
  });

  it('reconnect delegates to the current stream handle', () => {
    const reconnect = vi.fn();
    openStreamMock.mockImplementation(() => ({ close: () => {}, reconnect }));
    const { result } = renderStatusHook();

    act(() => result.current.reconnect());

    expect(reconnect).toHaveBeenCalledTimes(1);
  });

  it('re-subscribes and reports open again when the active instance changes', () => {
    const emits: ((s: StreamState) => void)[] = [];
    openStreamMock.mockImplementation(
      (_p: string, h: { onStateChange?: (s: StreamState, opts: { reconnectable: boolean }) => void }) => {
        emits.push((s) => h.onStateChange?.(s, { reconnectable: true }));
        h.onStateChange?.('open', { reconnectable: true });
        return { close: () => {}, reconnect: () => {} };
      },
    );
    const { result, rerender } = renderStatusHook();
    act(() => emits[0]('dead'));
    expect(result.current.state).toBe('dead');

    activeInstance.id = 'b';
    rerender();

    expect(openStreamMock).toHaveBeenCalledTimes(2);
    expect(result.current.state).toBe('open');
  });
});

interface CapturedHandlers {
  onEvent: (name: string, data: unknown) => void;
}

function Harness({
  enabled,
  onState,
}: {
  enabled: boolean;
  onState: (s: LogStreamState) => void;
}) {
  const s = useProcessLogStream({ processId: 1, cmd: 0, stream: 'out', enabled });
  onState(s);
  return null;
}

describe('cappedTail', () => {
  // Mostly plain units plus every class the cut can land on: a newline, a lone
  // high or low surrogate and a full pair.
  const unit = fc.oneof(
    { weight: 8, arbitrary: fc.constantFrom('a', 'Z', '0', ' ', 'é') },
    { weight: 1, arbitrary: fc.constantFrom('\n', '\ud800', '\udfff', '😀') },
  );
  const text = fc.array(unit, { maxLength: 40 }).map((units) => units.join(''));

  it('keeps a suffix at or under the cap on a whole character for every string and cap', () => {
    fc.assert(
      fc.property(text, fc.integer({ min: 0, max: 50 }), (s, cap) => {
        const tail = cappedTail(s, cap);
        expect(s.endsWith(tail)).toBe(true);
        if (s.length <= cap) {
          expect(tail).toBe(s);
        } else {
          expect(tail.length).toBeLessThanOrEqual(cap);
        }
        if (tail.length > 0 && tail.length < s.length) {
          // The cut never lands between the halves of a surrogate pair.
          const prev = s.charCodeAt(s.length - tail.length - 1);
          const first = s.charCodeAt(s.length - tail.length);
          expect(first >= 0xdc00 && first <= 0xdfff && prev >= 0xd800 && prev <= 0xdbff).toBe(false);
        }
      }),
    );
  });

  it('returns the content unchanged at exactly the cap', () => {
    expect(cappedTail('y'.repeat(10), 10)).toBe('y'.repeat(10));
  });

  it('keeps something when the only newline past the cut is the final character', () => {
    expect(cappedTail(`${'a'.repeat(10)}\n`, 10)).toBe(`${'a'.repeat(9)}\n`);
    expect(cappedTail('aaa\nbbb\n', 4)).toBe('bbb\n');
  });

  it('cuts mid-line at the hard cap when no newline follows the cut', () => {
    expect(cappedTail(`first\n${'x'.repeat(20)}`, 10)).toBe('x'.repeat(10));
    expect(cappedTail('first\nsecond', 6)).toBe('second');
  });
});

describe('useProcessLogStream', () => {
  // Animation frames run only when a test calls nextFrame, so a test decides which
  // chunks share a frame.
  const frames = new Map<number, FrameRequestCallback>();
  let lastFrameId = 0;
  const nextFrame = () =>
    act(() => {
      const due = [...frames.values()];
      frames.clear();
      due.forEach((cb) => cb(0));
    });
  const cancelAnimationFrameMock = vi.fn((id: number) => frames.delete(id));

  beforeEach(() => {
    openStreamMock.mockReset();
    cancelAnimationFrameMock.mockClear();
    frames.clear();
    activeInstance.id = 'a';
    vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => {
      frames.set(++lastFrameId, cb);
      return lastFrameId;
    });
    vi.stubGlobal('cancelAnimationFrame', cancelAnimationFrameMock);
  });
  afterEach(() => vi.unstubAllGlobals());

  /** `count` fixed-width `L000000` lines, so a tail cut is visible as a whole first line. */
  function lines(start: number, count: number): string {
    let out = '';
    for (let i = 0; i < count; i += 1) out += `L${String(start + i).padStart(6, '0')}\n`;
    return out;
  }

  function mountAndCapture() {
    let lastState: LogStreamState = { content: '', offset: 0, ended: false, truncated: false };
    let renders = 0;
    let captured: CapturedHandlers | undefined;
    const close = vi.fn();
    openStreamMock.mockImplementation((_path: string, handlers: CapturedHandlers) => {
      captured = handlers;
      return { close, reconnect: () => {} };
    });
    const view = render(<Harness enabled onState={(s) => { lastState = s; renders += 1; }} />);
    if (!captured) throw new Error('openStream was not called');
    return {
      emit: (name: string, data: unknown) => act(() => captured!.onEvent(name, data)),
      read: () => lastState,
      renders: () => renders,
      close,
      ...view,
    };
  }

  it('coalesces a frame of chunks into one publish, in order', () => {
    const { emit, read, renders } = mountAndCapture();
    const before = renders();

    emit('log.chunk', { content: 'hello' });
    emit('log.chunk', { content: ' world' });
    // The burst is collected, not published chunk by chunk.
    expect(read().content).toBe('');
    expect(renders()).toBe(before);

    nextFrame();

    expect(renders()).toBe(before + 1);
    expect(read().content).toBe('hello world');
    expect(read().offset).toBe(11);
    expect(read().truncated).toBe(false);
  });

  it('advances the offset by UTF-8 bytes, not UTF-16 units', () => {
    const { emit, read } = mountAndCapture();
    emit('log.chunk', { content: 'café' });
    emit('log.chunk', { content: ' 🚀' });
    nextFrame();
    expect(read().content).toBe('café 🚀');
    expect(read().offset).toBe(5 + 5);
  });

  it('appends nothing for a chunk without content', () => {
    const { emit, read } = mountAndCapture();
    emit('log.chunk', { content: 'a' });
    emit('log.chunk', {});
    nextFrame();
    expect(read().offset).toBe(1);
    expect(read().content).toBe('a');
  });

  it('marks ended on log.end', () => {
    const { emit, read } = mountAndCapture();
    expect(read().ended).toBe(false);
    emit('log.end', {});
    nextFrame();
    expect(read().ended).toBe(true);
  });

  it('keeps the buffer at or under the cap and the tail at a line boundary when a stream floods it', () => {
    const { emit, read } = mountAndCapture();
    const chunk = lines(0, 4096);
    const chunks = Math.ceil(MAX_LOG_BUFFER_CHARS / chunk.length) + 5;
    for (let i = 0; i < chunks; i += 1) emit('log.chunk', { content: lines(i * 4096, 4096) });

    nextFrame();

    const state = read();
    expect(state.content.length).toBeLessThanOrEqual(MAX_LOG_BUFFER_CHARS);
    expect(state.truncated).toBe(true);
    // A flood of chunks never marks the stream ended on its own.
    expect(state.ended).toBe(false);
    // The offset still counts every byte received, not only the retained tail.
    expect(state.offset).toBe(chunks * chunk.length);
    // The oldest lines were dropped and the tail starts on a whole line.
    expect(state.content).toMatch(/^L\d{6}\n/);
    expect(state.content.startsWith('L000000\n')).toBe(false);
    expect(state.content.endsWith(`L${String(chunks * 4096 - 1).padStart(6, '0')}\n`)).toBe(true);
  });

  it('caps the buffer even when no animation frame runs, as in a hidden tab', () => {
    const { emit, read, renders } = mountAndCapture();
    const before = renders();
    const chunk = lines(0, 4096);
    const chunks = Math.ceil(MAX_LOG_BUFFER_CHARS / chunk.length) + 5;

    for (let i = 0; i < chunks; i += 1) emit('log.chunk', { content: lines(i * 4096, 4096) });

    // No nextFrame() here: a hidden tab gets none, so the cap cannot wait for one.
    const state = read();
    expect(state.content.length).toBeLessThanOrEqual(MAX_LOG_BUFFER_CHARS);
    expect(state.truncated).toBe(true);
    // The published state lags only by the pending chunks; the frame's flush
    // catches the offset up to every byte received.
    expect(state.offset).toBeLessThanOrEqual(chunks * chunk.length);
    // And the flood published past the frame scheduler instead of holding every chunk.
    expect(renders()).toBeGreaterThan(before);

    nextFrame();

    expect(read().offset).toBe(chunks * chunk.length);
    expect(read().content.length).toBeLessThanOrEqual(MAX_LOG_BUFFER_CHARS);
  });

  it('does not mark truncated when the buffer fills exactly to the cap', () => {
    const { emit, read } = mountAndCapture();
    const chunk = 'x'.repeat(MAX_LOG_CHUNK_CHARS); // 16 × 256 Ki = 4 Mi exactly
    for (let i = 0; i < MAX_LOG_BUFFER_CHARS / chunk.length; i += 1) emit('log.chunk', { content: chunk });

    nextFrame();

    expect(read().content.length).toBe(MAX_LOG_BUFFER_CHARS);
    expect(read().truncated).toBe(false);
    expect(read().offset).toBe(MAX_LOG_BUFFER_CHARS);
  });

  it('cuts a single chunk larger than the chunk cap to its tail and still counts its bytes', () => {
    const { emit, read } = mountAndCapture();
    const huge = 'x'.repeat(MAX_LOG_CHUNK_CHARS + 10);

    emit('log.chunk', { content: huge });
    nextFrame();

    expect(read().content.length).toBeLessThanOrEqual(MAX_LOG_BUFFER_CHARS);
    expect(read().content).toBe(huge.slice(-MAX_LOG_CHUNK_CHARS));
    expect(read().truncated).toBe(true);
    expect(read().offset).toBe(huge.length);
  });

  it('clears the buffer and the truncation flag when the stream resubscribes', () => {
    let lastState: LogStreamState = { content: '', offset: 0, ended: false, truncated: false };
    let captured: CapturedHandlers | undefined;
    openStreamMock.mockImplementation((_path: string, handlers: CapturedHandlers) => {
      captured = handlers;
      return { close: () => {}, reconnect: () => {} };
    });
    const onState = (s: LogStreamState) => { lastState = s; };
    const { rerender } = render(<Harness enabled onState={onState} />);

    act(() => captured!.onEvent('log.chunk', { content: 'x'.repeat(MAX_LOG_CHUNK_CHARS + 1) }));
    nextFrame();
    expect(lastState.truncated).toBe(true);

    rerender(<Harness enabled={false} onState={onState} />);
    rerender(<Harness enabled onState={onState} />);

    expect(lastState).toEqual({ content: '', offset: 0, ended: false, truncated: false });
  });

  it('cancels the pending frame and closes the stream on unmount', () => {
    const { emit, unmount, close } = mountAndCapture();

    emit('log.chunk', { content: 'a' });
    const [pendingId] = [...frames.keys()];

    unmount();

    expect(cancelAnimationFrameMock).toHaveBeenCalledWith(pendingId);
    expect(frames.size).toBe(0);
    expect(close).toHaveBeenCalledTimes(1);
  });

  it('subscribes to the process log stream URL for the given process, cmd and stream', () => {
    openStreamMock.mockReturnValue({ close: () => {}, reconnect: () => {} });
    render(<Harness enabled onState={() => {}} />);

    expect(openStreamMock.mock.calls[0][0]).toBe('/api/v1/stream/processes/1/logs?cmd=0&stream=out');
  });

  it('closes its stream and re-subscribes when the active instance changes', () => {
    const closes: ReturnType<typeof vi.fn>[] = [];
    openStreamMock.mockImplementation(() => {
      const close = vi.fn();
      closes.push(close);
      return { close, reconnect: () => {} };
    });
    const onState = () => {};
    const { rerender } = render(<Harness enabled onState={onState} />);
    expect(openStreamMock).toHaveBeenCalledTimes(1);

    activeInstance.id = 'b';
    rerender(<Harness enabled onState={onState} />);

    expect(closes[0]).toHaveBeenCalledTimes(1);
    expect(openStreamMock).toHaveBeenCalledTimes(2);
  });
});

describe('useAgentReloadStream', () => {
  beforeEach(() => {
    openStreamMock.mockReset();
  });

  function ReloadHarness() {
    useAgentReloadStream();
    return null;
  }

  function mountWithSpy() {
    let captured: CapturedHandlers | undefined;
    openStreamMock.mockImplementation((_path: string, handlers: CapturedHandlers) => {
      captured = handlers;
      return { close: () => {}, reconnect: () => {} };
    });
    const qc = new QueryClient();
    const invalidate = vi.spyOn(qc, 'invalidateQueries');
    renderWithProviders(<ReloadHarness />, { client: qc });
    if (!captured) throw new Error('openStream not called');
    return {
      emit: (name: string, data: unknown) => act(() => captured!.onEvent(name, data)),
      keys: () => invalidate.mock.calls.map((c) => c[0]?.queryKey),
    };
  }

  it('the agent.reload frame invalidates the agents and load-errors queries, whatever the diff holds', () => {
    const { emit, keys } = mountWithSpy();

    emit('agent.reload', { added: ['a'], updated: [], removed: ['b'] });
    // An empty diff is still a completed reload (file edits reload inline), so
    // the frame itself is the signal, not its contents.
    emit('agent.reload', { added: [], updated: [], removed: [] });
    // A payload-less frame arrives as the raw empty string (sse.ts falls back
    // when JSON.parse throws) and invalidates too — the frame name is the signal.
    emit('agent.reload', '');

    // Both come from the same scan the frame announces, so each frame
    // invalidates the pair.
    expect(keys()).toEqual([
      queryKeys.agents(),
      queryKeys.agentLoadErrors(),
      queryKeys.agents(),
      queryKeys.agentLoadErrors(),
      queryKeys.agents(),
      queryKeys.agentLoadErrors(),
    ]);
  });

  it('a frame that is not a reload invalidates nothing', () => {
    const { emit, keys } = mountWithSpy();

    emit('process.status', { processId: 7, status: 'WORKING' });

    expect(keys()).toEqual([]);
  });

  it('subscribes to the agent reload stream URL', () => {
    openStreamMock.mockReturnValue({ close: () => {}, reconnect: () => {} });
    renderWithProviders(<ReloadHarness />);

    expect(openStreamMock.mock.calls[0][0]).toBe('/api/v1/stream/agents');
  });
});
