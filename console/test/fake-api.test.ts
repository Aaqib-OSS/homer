import { describe, it, expect } from 'vitest';
import { fakeApi, HANG, Reply } from './fake-api';

describe('fakeApi', () => {
  it('answers a request no route matches with a 404 and lists it as unhandled', async () => {
    const api = fakeApi({ 'GET /api/v1/agents': { agents: [] } });

    const response = await fetch('http://homer.test/api/v1/nowhere?x=1', {
      method: 'POST',
      headers: { 'X-Homer-CSRF': '1' },
      body: JSON.stringify({ a: 1 }),
    });

    expect(response.status).toBe(404);
    expect(response.statusText).toBe('Not Found');
    expect(api.unhandled).toEqual(['POST /api/v1/nowhere']);
    const [request] = api.requests;
    expect(request).toMatchObject({ method: 'POST', origin: 'http://homer.test', path: '/api/v1/nowhere', body: { a: 1 } });
    expect(request.query.get('x')).toBe('1');
    expect(request.headers.get('X-Homer-CSRF')).toBe('1');
  });

  it('answers a matched route with its body, its reply status, or what its function returns', async () => {
    const api = fakeApi({
      'GET /api/v1/agents': { agents: [] },
      'DELETE /api/v1/kill/7': new Reply(429),
      'GET /api/v1/status/7': (request: { query: URLSearchParams }) => ({ id: Number(request.query.get('id')) }),
    });

    const agents = await fetch('http://homer.test/api/v1/agents');
    const kill = await fetch('http://homer.test/api/v1/kill/7', { method: 'DELETE' });
    const status = await fetch('http://homer.test/api/v1/status/7?id=7');

    expect([agents.status, await agents.json()]).toEqual([200, { agents: [] }]);
    expect([kill.status, kill.statusText]).toEqual([429, 'Too Many Requests']);
    expect(await status.json()).toEqual({ id: 7 });
    expect(api.unhandled).toEqual([]);
    expect(api.sent('DELETE', '/api/v1/kill/7')).toHaveLength(1);
  });

  it('holds a HANG route open until the request is aborted', async () => {
    fakeApi({ 'GET /api/v1/health': HANG });
    const controller = new AbortController();

    const pending = fetch('http://homer.test/api/v1/health', { signal: controller.signal });
    controller.abort();

    await expect(pending).rejects.toMatchObject({ name: 'AbortError' });
  });

  it('answers a route function that returns a Reply or HANG the same way as the bare value', async () => {
    fakeApi({ 'GET /api/v1/agents': () => new Reply(503), 'GET /api/v1/health': () => HANG });
    const controller = new AbortController();

    const agents = await fetch('http://homer.test/api/v1/agents');
    const pending = fetch('http://homer.test/api/v1/health', { signal: controller.signal });
    controller.abort();

    expect([agents.status, agents.statusText]).toEqual([503, 'Service Unavailable']);
    await expect(pending).rejects.toMatchObject({ name: 'AbortError' });
  });
});
