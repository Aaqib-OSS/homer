'use client';

import { useCallback, useEffect, useRef, useState } from 'react';
import { useRouter } from 'next/navigation';
import { useAuth } from '@/lib/auth/auth-context';
import { safeReturnPath } from '@/lib/auth/return-path';
import { normalizeBaseUrl } from '@/lib/instances/url';
import type { Instance } from '@/lib/instances/store';

const SSO_ACCESS_DENIED_MESSAGE = "Your account isn't allowed on this instance.";
const SSO_FAILED_MESSAGE = 'Sign-in with SSO failed. Try again or contact your administrator.';

/** The query-string surface the SSO return needs, matching Next's readonly params. */
export interface SsoSearchParams {
  get(name: string): string | null;
  toString(): string;
}

function savedInstanceFor(
  instances: Instance[],
  endpointParam: string | null,
): Instance | undefined {
  if (!endpointParam) return undefined;
  try {
    const baseUrl = normalizeBaseUrl(endpointParam);
    return instances.find((i) => i.baseUrl === baseUrl);
  } catch {
    return undefined;
  }
}

function ssoErrorMessage(error: string): string {
  return error === 'access_denied' ? SSO_ACCESS_DENIED_MESSAGE : SSO_FAILED_MESSAGE;
}

function withoutResultParams(searchParams: SsoSearchParams | null | undefined): string {
  const params = new URLSearchParams(searchParams?.toString() ?? '');
  params.delete('login');
  params.delete('error');
  const query = params.toString();
  return query ? `/login?${query}` : '/login';
}

type SsoReturnAction =
  | { kind: 'error'; message: string }
  | { kind: 'complete'; instanceId: string; next: string | null }
  | { kind: 'none' };

interface SsoParamValues {
  login: string | null;
  error: string | null;
  endpointParam: string | null;
  nextParam: string | null;
}

interface SsoReturnParams extends SsoParamValues {
  key: string | null;
}

interface SsoReturnInput extends SsoParamValues {
  instances: Instance[];
}

function ssoResultKey(values: SsoParamValues): string | null {
  if (!values.login && !values.error) return null;
  return [values.login, values.error, values.endpointParam, values.nextParam]
    .map((value) => value ?? '')
    .join('|');
}

function readSsoParams(searchParams: SsoSearchParams | null | undefined): SsoReturnParams {
  const get = (name: string) => searchParams?.get(name) ?? null;
  const values = {
    login: get('login'),
    error: get('error'),
    endpointParam: get('endpoint'),
    nextParam: get('next'),
  };
  return { ...values, key: ssoResultKey(values) };
}

function ssoReturnAction({
  login,
  error,
  instances,
  endpointParam,
  nextParam,
}: SsoReturnInput): SsoReturnAction {
  if (error) return { kind: 'error', message: ssoErrorMessage(error) };
  if (login !== 'ok') return { kind: 'none' };
  const saved = savedInstanceFor(instances, endpointParam);
  return saved ? { kind: 'complete', instanceId: saved.id, next: nextParam } : { kind: 'none' };
}

/**
 * Consumes the backend's OIDC return params once: a saved instance is switched
 * to and its cookie session probed; an unsaved one is never activated (ADR-0011).
 */
export function useSsoReturn({
  instances,
  searchParams,
}: {
  instances: Instance[];
  searchParams: SsoSearchParams | null | undefined;
}) {
  const { switchInstance, completeSso } = useAuth();
  const router = useRouter();
  const [ssoError, setSsoError] = useState('');
  const handledRef = useRef<string | null>(null);
  const mountedRef = useRef(true);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  const { login, error, endpointParam, nextParam, key } = readSsoParams(searchParams);

  const finishSso = useCallback(
    (action: Extract<SsoReturnAction, { kind: 'complete' }>) => {
      switchInstance(action.instanceId);
      void completeSso().then((outcome) => {
        if (!mountedRef.current) return;
        if (outcome === 'ok') router.push(safeReturnPath(action.next));
        else setSsoError(SSO_FAILED_MESSAGE);
      });
    },
    [switchInstance, completeSso, router],
  );

  useEffect(() => {
    if (!key) {
      handledRef.current = null;
      return;
    }
    if (handledRef.current === key) return;
    handledRef.current = key;
    router.replace(withoutResultParams(searchParams));
    const action = ssoReturnAction({ login, error, instances, endpointParam, nextParam });
    const message = action.kind === 'error' ? action.message : '';
    queueMicrotask(() => {
      if (mountedRef.current) setSsoError(message);
    });
    if (action.kind === 'complete') finishSso(action);
  }, [key, login, error, instances, endpointParam, nextParam, searchParams, router, finishSso]);

  return ssoError;
}
