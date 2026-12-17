'use client';

import { useCallback, useSyncExternalStore } from 'react';

/**
 * A boolean localStorage flag shared by every hook that uses the same key.
 * The server and first client render are always false, so a stored choice
 * cannot cause a hydration mismatch.
 */
export function usePersistedFlag(
  key: string,
  activeValue: string,
  inactiveValue: string,
): { value: boolean; toggle: () => void } {
  const value = useSyncExternalStore(
    subscribe,
    () => readFlag(key, activeValue),
    () => false,
  );
  const toggle = useCallback(() => {
    writeFlag({ key, active: !readFlag(key, activeValue), activeValue, inactiveValue });
  }, [key, activeValue, inactiveValue]);
  return { value, toggle };
}

const listeners = new Set<() => void>();

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

function readFlag(key: string, activeValue: string): boolean {
  if (typeof window === 'undefined') return false;
  try {
    return localStorage.getItem(key) === activeValue;
  } catch {
    return false;
  }
}

function writeFlag({
  key,
  active,
  activeValue,
  inactiveValue,
}: {
  key: string;
  active: boolean;
  activeValue: string;
  inactiveValue: string;
}): void {
  if (typeof window !== 'undefined') {
    try {
      localStorage.setItem(key, active ? activeValue : inactiveValue);
    } catch {
      // Storage unavailable: the in-memory toggle still applies.
    }
  }
  listeners.forEach((l) => l());
}