import { beforeEach, describe, expect, it, vi } from 'vitest';
import { screen, waitFor } from '@testing-library/react';
import LoginPage from './page';
import { fakeApi, HANG, Reply } from '@/test/fake-api';
import { admin } from '@/test/fixtures';
import { openAt, router } from '@/test/navigation';
import { renderWithProviders } from '@/test/render';
import { API_ORIGIN } from '@/test/runtime-config';
import { resetInstancesStoreForTests } from '@/lib/instances/store';

// Per file: Vitest hoists vi.hoisted / vi.mock above this file's imports only, and the config must precede app-config.
await vi.hoisted(async () => {
  Object.assign(window, {
    __HOMER_CONFIG__: { apiBaseUrl: 'http://homer.test', authEnabled: true, authMode: 'cookie' },
  });
});
vi.mock('next/navigation', () => import('@/test/navigation'));

describe('LoginPage SSO through the API client', () => {
  beforeEach(() => {
    resetInstancesStoreForTests();
  });

  it('completes login=ok for a saved instance, probes /auth/me over cookies, and routes to next', async () => {
    const api = fakeApi({
      'GET /api/v1/auth/methods': { password: true, oidc: { label: 'Sign in with SSO' } },
      'GET /api/v1/auth/me': admin(),
    });
    openAt('/login?login=ok&endpoint=http%3A%2F%2Fhomer.test&next=%2Fprocesses%2F7');
    renderWithProviders(<LoginPage />, { auth: true });

    await waitFor(() => expect(router.push).toHaveBeenCalledWith('/processes/7'));
    expect(router.replace).toHaveBeenCalledWith('/login?endpoint=http%3A%2F%2Fhomer.test&next=%2Fprocesses%2F7');

    const meRequests = api.sent('GET', '/api/v1/auth/me');
    expect(meRequests.length).toBeGreaterThanOrEqual(2);
    expect(meRequests.every((r) => r.headers.get('X-Homer-CSRF') === '1')).toBe(true);
    for (const request of api.sent('GET', '/api/v1/auth/methods')) {
      expect(request.origin).toBe(API_ORIGIN);
      expect(request.headers.get('X-Homer-CSRF')).toBeNull();
      expect(request.headers.get('Authorization')).toBeNull();
    }
    expect(api.unhandled).toEqual([]);
  });

  it.each([
    ['500', new Reply(500)],
    ['HANG', HANG],
  ])('/auth/methods %s leaves the password form working with no SSO button', async (_label, route) => {
    const api = fakeApi({
      'GET /api/v1/auth/methods': route,
      'GET /api/v1/auth/me': new Reply(401),
    });
    openAt('/login?endpoint=http%3A%2F%2Fhomer.test');
    renderWithProviders(<LoginPage />, { auth: true });

    await waitFor(() => expect(api.sent('GET', '/api/v1/auth/methods')).toHaveLength(1));
    expect(screen.queryByRole('button', { name: /sign in with sso/i })).not.toBeInTheDocument();
    expect(screen.getByLabelText(/username/i)).toBeInTheDocument();
    expect(screen.getByLabelText(/^password$/i)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /^login$/i })).toBeEnabled();
  });
});
