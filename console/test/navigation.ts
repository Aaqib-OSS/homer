import { useSyncExternalStore } from 'react';
import { vi } from 'vitest';

/**
 * A stand-in for `next/navigation` whose `push` and `replace` move a URL the hooks re-render on.
 * Install with `vi.mock('next/navigation', () => import('@/test/navigation'))`.
 */
let current = { pathname: '/', searchParams: new URLSearchParams() };
const listeners = new Set<() => void>();

function moveTo(href: string): void {
  const url = new URL(href, `http://console.test${current.pathname}`);
  current = { pathname: url.pathname, searchParams: url.searchParams };
  listeners.forEach((listener) => listener());
}

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

function useLocation() {
  return useSyncExternalStore(subscribe, () => current);
}

export const router = {
  push: vi.fn(moveTo),
  replace: vi.fn(moveTo),
  back: vi.fn(),
  forward: vi.fn(),
  refresh: vi.fn(),
  prefetch: vi.fn(),
};

/** Starts a test at `href` with a fresh call history on `router`. */
export function openAt(href: string): void {
  Object.values(router).forEach((fn) => fn.mockClear());
  moveTo(href);
}

export function usePathname(): string {
  return useLocation().pathname;
}

export function useSearchParams(): URLSearchParams {
  return useLocation().searchParams;
}

export function useRouter() {
  return router;
}
