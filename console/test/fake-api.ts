import { onTestFinished, vi } from 'vitest';

/** One request the console sent, as the backend would read it. */
export interface SentRequest {
  method: string;
  origin: string;
  path: string;
  query: URLSearchParams;
  headers: Headers;
  body: unknown;
}

/** A route's answer with an explicit HTTP status; a bare value answers 200 with it as the JSON body. */
export class Reply {
  constructor(
    readonly status: number,
    readonly body?: unknown,
  ) {}
}

/** A route answer that never resolves: the request ends only when the client aborts it. */
export const HANG = Symbol('hang');

/** A JSON body, a {@link Reply}, {@link HANG}, or a function of the request returning one of them. */
export type Route = unknown;
/** Keyed `'<METHOD> <path>'`, the path without its query string. */
export type Routes = Record<string, Route>;

const STATUS_TEXT: Record<number, string> = { 200: 'OK', 204: 'No Content', 404: 'Not Found', 500: 'Internal Server Error' };

function toSentRequest(input: string, init: RequestInit): SentRequest {
  const url = new URL(input);
  return {
    method: init.method ?? 'GET',
    origin: url.origin,
    path: url.pathname,
    query: url.searchParams,
    headers: new Headers(init.headers),
    body: typeof init.body === 'string' ? JSON.parse(init.body) : init.body,
  };
}

function toResponse({ status, body }: Reply): Response {
  return new Response(body === undefined ? null : JSON.stringify(body), {
    status,
    statusText: STATUS_TEXT[status] ?? '',
    headers: { 'Content-Type': 'application/json' },
  });
}

function hang(signal: AbortSignal | null | undefined): Promise<Response> {
  return new Promise((_, reject) => {
    signal?.addEventListener('abort', () => reject(Object.assign(new Error('The operation was aborted.'), { name: 'AbortError' })));
  });
}

/**
 * Replaces the global `fetch` for the current test with a router over `routes`, so the real API client runs.
 * A request no route matches answers 404 and is listed in `unhandled`.
 */
export function fakeApi(routes: Routes) {
  const requests: SentRequest[] = [];
  const unhandled: string[] = [];
  vi.stubGlobal('fetch', async (input: string, init: RequestInit = {}) => {
    const request = toSentRequest(input, init);
    requests.push(request);
    const key = `${request.method} ${request.path}`;
    if (!(key in routes)) {
      unhandled.push(key);
      return toResponse(new Reply(404, { error: `no fake route for ${key}` }));
    }
    const route = routes[key];
    const answer = typeof route === 'function' ? route(request) : route;
    if (answer === HANG) return hang(init.signal);
    return toResponse(answer instanceof Reply ? answer : new Reply(200, answer));
  });
  onTestFinished(() => {
    vi.unstubAllGlobals();
  });
  return {
    requests,
    unhandled,
    sent: (method: string, path: string) => requests.filter((r) => r.method === method && r.path === path),
  };
}
