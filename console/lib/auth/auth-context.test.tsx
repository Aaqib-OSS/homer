import { describe, it, expect, vi, beforeEach } from 'vitest';
import { screen, act, waitFor } from '@testing-library/react';

const getAuthMe = vi.fn();
const login = vi.fn();
const logout = vi.fn();
const getHeartbeat = vi.fn();

const actualClient = vi.hoisted(() => ({
  ref: null as null | typeof import('@/lib/api/client'),
}));

vi.mock('@/lib/api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/lib/api/client')>();
  actualClient.ref = actual;
  return {
    ...actual,
    homerApi: {
      getAuthMe: () => getAuthMe(),
      login: (u: string, p: string) => login(u, p),
      logout: () => logout(),
      getHeartbeat: () => getHeartbeat(),
    },
  };
});

vi.mock('@/lib/config/app-config', () => ({
  appConfig: {
    api: { timeout: 5000, baseUrl: '' },
    auth: { enabled: true, mode: 'cookie', tokenKey: 'homer_auth_token' },
  },
}));

import { useAuth } from './auth-context';
import { notifyAuthExpired } from './auth-expired-bus';
import { LoginOutcomeProbe, SsoProbe, StatusProbe, renderWithProvider } from './auth-test-utils';
import { HomerApiError } from '@/lib/api/client';
import { fakeApi, Reply } from '@/test/fake-api';
import { admin } from '@/test/fixtures';
import {
  getActiveInstance,
  resetInstancesStoreForTests,
  setActiveInstance,
  upsertInstance,
} from '@/lib/instances/store';

describe('AuthProvider (cookie mode)', () => {
  beforeEach(() => {
    getAuthMe.mockReset();
    login.mockReset();
    logout.mockReset();
    getHeartbeat.mockReset();
    resetInstancesStoreForTests();
  });

  // A button whose login() outcome the test reads back, for the classification cases.
  function loginCapture() {
    let outcome: string | undefined;
    renderWithProvider(
      <LoginOutcomeProbe
        onResult={(r) => {
          outcome = r;
        }}
      />,
    );
    return async () => {
      await act(async () => {
        screen.getByText('do-login').click();
      });
      return outcome;
    };
  }

  it('starts in loading then transitions to authed once /auth/me resolves', async () => {
    getAuthMe.mockResolvedValue({ username: 'alice', role: 'admin', grants: [] });
    renderWithProvider();

    expect(screen.getByTestId('status')).toHaveTextContent('loading');
    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('authed'),
    );
    expect(screen.getByTestId('username')).toHaveTextContent('alice');
  });

  it('falls through to anon when /auth/me rejects (401-like)', async () => {
    getAuthMe.mockRejectedValue(new Error('401'));
    renderWithProvider();
    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('anon'),
    );
    expect(screen.getByTestId('username')).toHaveTextContent('');
  });

  it('login posts credentials, fetches /me, seeds the cache, and lands authed', async () => {
    let probeShouldSucceed = false;
    getAuthMe.mockImplementation(() => {
      if (probeShouldSucceed) {
        return Promise.resolve({ username: 'alice', role: 'admin', grants: [] });
      }
      return Promise.reject(new Error('401'));
    });
    login.mockImplementation(() => {
      probeShouldSucceed = true;
      return Promise.resolve(undefined);
    });

    const { client } = renderWithProvider();
    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('anon'),
    );

    await act(async () => {
      screen.getByText('do-login').click();
    });

    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('authed'),
    );
    expect(login).toHaveBeenCalledWith('alice', 'pw');
    expect(getAuthMe).toHaveBeenCalled();
    expect(client.getQueryData(['auth', 'me'])).toEqual({ username: 'alice', role: 'admin', grants: [] });
  });

  it('login never transitions through loading after the initial anon state', async () => {
    // After the probe resolves once, login() never bounces status back to 'loading'.
    let probeShouldSucceed = false;
    getAuthMe.mockImplementation(() => {
      if (probeShouldSucceed) {
        return Promise.resolve({ username: 'alice', role: 'admin', grants: [] });
      }
      return Promise.reject(new Error('401'));
    });
    login.mockImplementation(() => {
      probeShouldSucceed = true;
      return Promise.resolve(undefined);
    });

    const seenStatuses: string[] = [];
    function StatusRecorder() {
      const { status } = useAuth();
      seenStatuses.push(status);
      return null;
    }

    renderWithProvider(
      <>
        <StatusRecorder />
        <StatusProbe />
      </>,
    );

    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('anon'),
    );
    // Drop the initial transient 'loading' (first render before the probe
    // settles) — we only care about post-anon behavior.
    const indexOfAnon = seenStatuses.indexOf('anon');
    expect(indexOfAnon).toBeGreaterThanOrEqual(0);
    const postAnon = seenStatuses.slice(indexOfAnon);
    expect(postAnon).not.toContain('loading');
    seenStatuses.length = 0;

    await act(async () => {
      screen.getByText('do-login').click();
    });

    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('authed'),
    );
    // The post-login render sequence must go anon → authed without bouncing
    // through loading.
    expect(seenStatuses).not.toContain('loading');
    expect(seenStatuses).toContain('authed');
  });

  it('exposes the principal synchronously after login (no flicker through user=undefined)', async () => {
    // login() seeds both status and user in one synchronous update.
    let probeShouldSucceed = false;
    getAuthMe.mockImplementation(() => {
      if (probeShouldSucceed) {
        return Promise.resolve({ username: 'alice', role: 'admin', grants: [] });
      }
      return Promise.reject(new Error('401'));
    });
    login.mockImplementation(() => {
      probeShouldSucceed = true;
      return Promise.resolve(undefined);
    });

    renderWithProvider();
    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('anon'),
    );

    await act(async () => {
      screen.getByText('do-login').click();
    });

    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('authed'),
    );
    expect(screen.getByTestId('username')).toHaveTextContent('alice');
  });

  it('clears the authed override when the auth-expired bus fires', async () => {
    // An auth-expired notification drops the override back to 'anon'.
    let probeShouldSucceed = false;
    getAuthMe.mockImplementation(() => {
      if (probeShouldSucceed) {
        return Promise.resolve({ username: 'alice', role: 'admin', grants: [] });
      }
      return Promise.reject(new Error('401'));
    });
    login.mockImplementation(() => {
      probeShouldSucceed = true;
      return Promise.resolve(undefined);
    });

    renderWithProvider();
    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('anon'),
    );

    await act(async () => {
      screen.getByText('do-login').click();
    });
    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('authed'),
    );

    await act(async () => {
      notifyAuthExpired('http-401');
    });

    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('anon'),
    );
  });

  it('logout calls homerApi.logout, clears cache, and forces anon', async () => {
    getAuthMe.mockResolvedValue({ username: 'alice', role: 'admin', grants: [] });
    logout.mockResolvedValue(undefined);

    const { client } = renderWithProvider();
    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('authed'),
    );
    client.setQueryData(['scratch'], { keep: true });

    await act(async () => {
      screen.getByText('do-logout').click();
    });

    expect(logout).toHaveBeenCalled();
    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('anon'),
    );
    expect(client.getQueryData(['scratch'])).toBeUndefined();
    expect(screen.getByTestId('logout-outcome')).toHaveTextContent('ok');
  });

  /** Renders an authed session with a scratch cache entry, then logs out against a failing server. */
  async function logoutAgainstFailingServer() {
    getAuthMe.mockResolvedValue({ username: 'alice', role: 'admin', grants: [] });
    logout.mockRejectedValue(new HomerApiError('Service Unavailable', { status: 503 }));
    const { client } = renderWithProvider();
    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('authed'),
    );
    client.setQueryData(['scratch'], { keep: true });
    await act(async () => {
      screen.getByText('do-logout').click();
    });
    await waitFor(() =>
      expect(screen.getByTestId('logout-outcome')).not.toBeEmptyDOMElement(),
    );
    return client;
  }

  it('logout reports server-unconfirmed when the request fails', async () => {
    await logoutAgainstFailingServer();
    expect(screen.getByTestId('logout-outcome')).toHaveTextContent('server-unconfirmed');
  });

  it('a failed logout still signs out locally', async () => {
    await logoutAgainstFailingServer();
    expect(screen.getByTestId('status')).toHaveTextContent('anon');
  });

  it('a failed logout still clears the cached data', async () => {
    const client = await logoutAgainstFailingServer();
    expect(client.getQueryData(['scratch'])).toBeUndefined();
  });

  it('signOutAndSwitch signs out and re-probes without ever publishing anon', async () => {
    // A plain logout() + switchInstance() pins the override to anon in between,
    // and the dashboard gate redirects on that — the helper must never do so.
    getAuthMe.mockResolvedValue({ username: 'alice', role: 'admin', grants: [] });
    logout.mockResolvedValue(undefined);

    const seenStatuses: string[] = [];
    function SignOutAndSwitchProbe() {
      const { status, signOutAndSwitch } = useAuth();
      seenStatuses.push(status);
      return (
        <div>
          <div data-testid="status">{status}</div>
          <button onClick={() => void signOutAndSwitch('remote')}>do-sign-out-switch</button>
        </div>
      );
    }

    upsertInstance({ id: 'remote', label: 'Remote', baseUrl: 'https://b.example.com', mode: 'cookie' });
    renderWithProvider(<SignOutAndSwitchProbe />);
    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('authed'),
    );
    seenStatuses.length = 0;

    await act(async () => {
      screen.getByText('do-sign-out-switch').click();
    });
    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('authed'),
    );

    // One server logout while the removed instance was still active, then the
    // re-probe against the new one — and never an anon reading in between.
    expect(logout).toHaveBeenCalledTimes(1);
    expect(seenStatuses).not.toContain('anon');
    expect(seenStatuses).toContain('loading');
    expect(getActiveInstance().id).toBe('remote');
  });

  it('login returns rate-limited when the login endpoint responds 429', async () => {
    // A 429 is its own outcome, so the form says wait, not invalid credentials.
    getAuthMe.mockRejectedValue(new Error('401')); // mount lands anon
    login.mockRejectedValue(new HomerApiError('Too Many Requests', { status: 429 }));

    let outcome: string | undefined;
    renderWithProvider(
      <LoginOutcomeProbe
        onResult={(r) => {
          outcome = r;
        }}
      />,
    );
    await act(async () => {
      screen.getByText('do-login').click();
    });
    await waitFor(() => expect(outcome).toBe('rate-limited'));
  });

  it.each([
    ['invalid-credentials', () => new HomerApiError('Unauthorized', { status: 401 })],
    ['error', () => new HomerApiError('Server Error', { status: 500 })],
    ['error', () => new Error('Failed to fetch')],
  ])('login reports %s when the credential POST is rejected', async (expected, failure) => {
    // A 401 is the password being wrong; every other rejection — a 500, a network
    // failure — is the console failing to reach the server, and the form says so.
    getAuthMe.mockRejectedValue(new Error('401')); // mount lands anon
    login.mockRejectedValue(failure());

    const submit = loginCapture();
    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('anon'),
    );

    expect(await submit()).toBe(expected);
  });

  it('reads a status only off the client\'s own error type', async () => {
    // Only HomerApiError carries a backend status; a foreign `status` field is not a 429.
    getAuthMe.mockRejectedValue(new Error('401')); // mount lands anon
    login.mockRejectedValue(Object.assign(new Error('Too Many Requests'), { status: 429 }));

    const submit = loginCapture();
    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('anon'),
    );

    expect(await submit()).toBe('error');
  });

  it('reports the /auth/me re-probe failure, not the accepted credential POST', async () => {
    // The POST succeeds but the session probe behind it is rejected — the login
    // limiter's 429 here must still reach the form as rate-limited.
    let probes = 0;
    getAuthMe.mockImplementation(() => {
      probes += 1;
      return probes === 1
        ? Promise.reject(new Error('401'))
        : Promise.reject(new HomerApiError('Too Many Requests', { status: 429 }));
    });
    login.mockResolvedValue(undefined);

    const submit = loginCapture();
    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('anon'),
    );

    expect(await submit()).toBe('rate-limited');
    expect(login).toHaveBeenCalledWith('alice', 'pw');
    expect(screen.getByTestId('status')).toHaveTextContent('anon');
  });

  it('maps /me role and grants into the auth user', async () => {
    getAuthMe.mockResolvedValue({
      username: 'bob',
      role: null,
      grants: [{ agents: ['deploy-*'], actions: ['run', 'read'] }],
    });

    renderWithProvider();

    await waitFor(() =>
      expect(screen.getByTestId('status')).toHaveTextContent('authed'),
    );
    expect(screen.getByTestId('username')).toHaveTextContent('bob');
    expect(screen.getByTestId('role')).toHaveTextContent('');
    expect(screen.getByTestId('grant-count')).toHaveTextContent('1');
  });

  function ssoCapture() {
    let outcome: string | undefined;
    renderWithProvider(
      <SsoProbe
        onResult={(r) => {
          outcome = r;
        }}
      />,
    );
    return async () => {
      await act(async () => {
        screen.getByText('do-complete-sso').click();
      });
      return outcome;
    };
  }

  it('completeSso probes /auth/me once, seeds the cache, and lands authed', async () => {
    getAuthMe.mockRejectedValue(new Error('401'));
    const complete = ssoCapture();
    await waitFor(() => expect(screen.getByTestId('status')).toHaveTextContent('anon'));

    getAuthMe.mockReset();
    getAuthMe.mockResolvedValue({ username: 'alice', role: 'admin', grants: [] });

    expect(await complete()).toBe('ok');
    expect(getAuthMe).toHaveBeenCalledTimes(1);
    expect(screen.getByTestId('status')).toHaveTextContent('authed');
    expect(screen.getByTestId('username')).toHaveTextContent('alice');
  });

  it.each([
    ['invalid-credentials', () => new HomerApiError('Unauthorized', { status: 401 })],
    ['error', () => new HomerApiError('Server Error', { status: 500 })],
    ['error', () => new Error('Failed to fetch')],
  ])('completeSso reports %s without retrying when /auth/me fails', async (expected, failure) => {
    getAuthMe.mockRejectedValue(new Error('401'));
    const complete = ssoCapture();
    await waitFor(() => expect(screen.getByTestId('status')).toHaveTextContent('anon'));

    getAuthMe.mockReset();
    getAuthMe.mockRejectedValue(failure());

    expect(await complete()).toBe(expected);
    expect(getAuthMe).toHaveBeenCalledTimes(1);
    expect(screen.getByTestId('status')).toHaveTextContent('anon');
  });

  function useRealCookieFetch(): void {
    localStorage.clear();
    resetInstancesStoreForTests();
    upsertInstance({ id: 'real', label: 'Real', baseUrl: 'http://homer.test', mode: 'cookie' });
    setActiveInstance('real');
    getAuthMe.mockImplementation(() => actualClient.ref!.homerApi.getAuthMe());
  }

  it('completeSso probes /auth/me once over the cookie transport with X-Homer-CSRF and lands authed', async () => {
    let authed = false;
    const api = fakeApi({
      'GET /api/v1/auth/me': () => (authed ? admin() : new Reply(401)),
    });
    useRealCookieFetch();

    const complete = ssoCapture();
    await waitFor(() => expect(screen.getByTestId('status')).toHaveTextContent('anon'));
    const before = api.sent('GET', '/api/v1/auth/me').length;

    authed = true;
    expect(await complete()).toBe('ok');

    const requests = api.sent('GET', '/api/v1/auth/me');
    expect(requests).toHaveLength(before + 1);
    const probe = requests[requests.length - 1];
    expect(probe.origin).toBe('http://homer.test');
    expect(probe.headers.get('X-Homer-CSRF')).toBe('1');
    expect(api.unhandled).toEqual([]);
    expect(screen.getByTestId('status')).toHaveTextContent('authed');
    expect(screen.getByTestId('username')).toHaveTextContent('alice');
  });

  it.each([
    ['invalid-credentials', 401],
    ['error', 503],
  ])('completeSso over the cookie transport reports %s for /auth/me %i without retrying', async (expected, status) => {
    const api = fakeApi({ 'GET /api/v1/auth/me': new Reply(status) });
    useRealCookieFetch();

    const complete = ssoCapture();
    await waitFor(() => expect(screen.getByTestId('status')).toHaveTextContent('anon'));
    const before = api.sent('GET', '/api/v1/auth/me').length;

    expect(await complete()).toBe(expected);

    const requests = api.sent('GET', '/api/v1/auth/me');
    expect(requests).toHaveLength(before + 1);
    expect(requests[requests.length - 1].headers.get('X-Homer-CSRF')).toBe('1');
    expect(api.unhandled).toEqual([]);
    expect(screen.getByTestId('status')).toHaveTextContent('anon');
  });
});
