import { readCappedBody } from './bounded-body';
import type { AuthMethodsResponse } from '@/types/homer';

// CWE-400: auth-method discovery is unauthenticated and attacker-influenced, so
// the console bounds its wait, body and label before rendering anything.
export const AUTH_METHODS_TIMEOUT_MS = 5_000;
export const MAX_AUTH_METHODS_BYTES = 4 * 1024;
export const MAX_OIDC_LABEL_CHARS = 200;

function parseOidc(raw: unknown): AuthMethodsResponse['oidc'] | undefined {
  if (raw === null) return null;
  if (typeof raw !== 'object' || Array.isArray(raw)) return undefined;
  const label = (raw as { label?: unknown }).label;
  if (typeof label !== 'string' || label.trim().length === 0 || label.length > MAX_OIDC_LABEL_CHARS) {
    return undefined;
  }
  return { label };
}

function parseAuthMethods(raw: unknown): AuthMethodsResponse | null {
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) return null;
  const { password, oidc: rawOidc } = raw as { password?: unknown; oidc?: unknown };
  if (typeof password !== 'boolean' || !('oidc' in raw)) return null;
  const oidc = parseOidc(rawOidc);
  return oidc === undefined ? null : { password, oidc };
}

/**
 * Public auth-method discovery for `baseUrl`, without cookies or auth headers.
 * Returns `null` on any transport, shape, size or label failure, so the caller fails closed.
 */
export async function getAuthMethods(
  baseUrl: string,
  signal?: AbortSignal,
): Promise<AuthMethodsResponse | null> {
  if (signal?.aborted) return null;
  const controller = new AbortController();
  const forwardAbort = () => controller.abort();
  signal?.addEventListener('abort', forwardAbort);
  const timeout = setTimeout(() => controller.abort(), AUTH_METHODS_TIMEOUT_MS);
  try {
    const response = await fetch(`${baseUrl}/api/v1/auth/methods`, {
      credentials: 'omit',
      signal: controller.signal,
    });
    if (!response.ok) return null;
    const { content, truncated } = await readCappedBody(response, MAX_AUTH_METHODS_BYTES);
    if (truncated) return null;
    return parseAuthMethods(JSON.parse(content));
  } catch {
    return null;
  } finally {
    clearTimeout(timeout);
    signal?.removeEventListener('abort', forwardAbort);
  }
}
