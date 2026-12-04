import { describe, it, expect } from 'vitest';
import { act, renderHook } from '@testing-library/react';
import { openAt, router, usePathname, useSearchParams } from './navigation';

function useLocation() {
  return { pathname: usePathname(), query: useSearchParams().toString() };
}

describe('next/navigation stand-in', () => {
  it('re-renders its hooks on the URL router.replace moves to', () => {
    openAt('/processes?status=FAILED');
    const { result } = renderHook(useLocation);
    expect(result.current).toEqual({ pathname: '/processes', query: 'status=FAILED' });

    act(() => router.replace('/processes?status=KILLED&offset=50'));

    expect(result.current).toEqual({ pathname: '/processes', query: 'status=KILLED&offset=50' });
    expect(router.replace).toHaveBeenCalledWith('/processes?status=KILLED&offset=50');
  });

  it('resolves a relative push against the current path', () => {
    openAt('/agents/demo');
    const { result } = renderHook(useLocation);

    act(() => router.push('?tab=history'));

    expect(result.current).toEqual({ pathname: '/agents/demo', query: 'tab=history' });
  });

  it('starts each test with an empty call history', () => {
    router.push('/processes/1');

    openAt('/processes');

    expect(router.push).not.toHaveBeenCalled();
  });
});
