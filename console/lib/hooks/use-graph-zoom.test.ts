import { act, renderHook } from '@testing-library/react';
import { createRef } from 'react';
import { describe, expect, it, vi } from 'vitest';
import {
  clampScale,
  fitScale,
  MAX_SCALE,
  MIN_SCALE,
  useGraphZoom,
  type ZoomWheelEvent,
} from './use-graph-zoom';

const wheel = (over: Partial<ZoomWheelEvent> = {}): ZoomWheelEvent => ({
  ctrlKey: false,
  metaKey: false,
  deltaY: -1,
  preventDefault: vi.fn(),
  ...over,
});

describe('fitScale / clampScale', () => {
  it('fits a wide graph to the card without magnifying a small one', () => {
    expect(fitScale(1600, 800)).toBe(0.5);
    expect(fitScale(400, 800)).toBe(1);
  });

  it('falls back to 1 for zero or non-finite widths', () => {
    expect(fitScale(0, 800)).toBe(1);
    expect(fitScale(1600, 0)).toBe(1);
    expect(fitScale(Number.NaN, 800)).toBe(1);
    expect(fitScale(1600, Number.POSITIVE_INFINITY)).toBe(1);
  });

  it('clamps to the scale range and maps non-finite values to 1', () => {
    expect(clampScale(100)).toBe(MAX_SCALE);
    expect(clampScale(0)).toBe(MIN_SCALE);
    expect(clampScale(Number.NaN)).toBe(1);
  });
});

describe('useGraphZoom', () => {
  it('opens fitted to width and resets back to fit', () => {
    const { result } = renderHook(() => useGraphZoom(1600, 800, { current: null }));
    expect(result.current.scale).toBe(0.5);
    act(() => result.current.zoomIn());
    expect(result.current.scale).toBe(0.75);
    act(() => result.current.reset());
    expect(result.current.scale).toBe(0.5);
  });

  it('never exceeds the clamp on repeated zoom in/out and wheel', () => {
    const { result } = renderHook(() => useGraphZoom(1000, 1000, { current: null }));
    for (let i = 0; i < 50; i++) {
      act(() => result.current.zoomIn());
      act(() => result.current.onWheel(wheel({ ctrlKey: true, deltaY: -1 })));
    }
    expect(result.current.scale).toBe(MAX_SCALE);
    for (let i = 0; i < 50; i++) {
      act(() => result.current.zoomOut());
      act(() => result.current.onWheel(wheel({ metaKey: true, deltaY: 1 })));
    }
    expect(result.current.scale).toBe(MIN_SCALE);
  });

  it('ignores a wheel without Ctrl/⌘', () => {
    const { result } = renderHook(() => useGraphZoom(1000, 1000, { current: null }));
    const event = wheel();
    act(() => result.current.onWheel(event));
    expect(result.current.scale).toBe(1);
    expect(event.preventDefault).not.toHaveBeenCalled();
  });

  it('re-fits when the graph or card width changes', () => {
    const { result, rerender } = renderHook(({ w }) => useGraphZoom(w, 800, { current: null }), {
      initialProps: { w: 1600 },
    });
    expect(result.current.scale).toBe(0.5);
    rerender({ w: 800 });
    expect(result.current.scale).toBe(1);
  });

  it('binds a non-passive wheel listener to the target element', () => {
    const target = document.createElement('div');
    const ref = createRef<Element>();
    Object.defineProperty(ref, 'current', { value: target, writable: true });
    const { result, unmount } = renderHook(() => useGraphZoom(1000, 1000, ref));
    const event = new WheelEvent('wheel', { deltaY: -1, ctrlKey: true, cancelable: true });
    act(() => {
      target.dispatchEvent(event);
    });
    expect(event.defaultPrevented).toBe(true);
    expect(result.current.scale).toBe(1.25);
    unmount();
    const after = new WheelEvent('wheel', { deltaY: -1, ctrlKey: true, cancelable: true });
    act(() => {
      target.dispatchEvent(after);
    });
    expect(after.defaultPrevented).toBe(false);
    expect(result.current.scale).toBe(1.25);
  });
});