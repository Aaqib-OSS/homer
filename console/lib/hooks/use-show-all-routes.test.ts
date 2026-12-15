import { act, renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { useShowAllRoutes } from './use-show-all-routes';

describe('useShowAllRoutes', () => {
  afterEach(() => {
    localStorage.clear();
    vi.restoreAllMocks();
  });

  it('defaults to the focused view with empty storage', () => {
    const { result } = renderHook(() => useShowAllRoutes());
    expect(result.current.showAllRoutes).toBe(false);
  });

  it('persists the toggle and reads it back on a fresh mount', () => {
    const first = renderHook(() => useShowAllRoutes());
    act(() => first.result.current.toggle());
    expect(first.result.current.showAllRoutes).toBe(true);
    expect(localStorage.getItem('homer:show-all-routes')).toBe('true');

    const second = renderHook(() => useShowAllRoutes());
    expect(second.result.current.showAllRoutes).toBe(true);

    act(() => second.result.current.toggle());
    expect(localStorage.getItem('homer:show-all-routes')).toBe('false');
  });

  it('treats a garbage stored value as the default', () => {
    localStorage.setItem('homer:show-all-routes', 'yes');
    const { result } = renderHook(() => useShowAllRoutes());
    expect(result.current.showAllRoutes).toBe(false);
  });

  it('falls back to the default without throwing when storage throws', () => {
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('localStorage unavailable');
    });
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('localStorage unavailable');
    });
    const { result } = renderHook(() => useShowAllRoutes());
    expect(result.current.showAllRoutes).toBe(false);
    expect(() => act(() => result.current.toggle())).not.toThrow();
  });
});