import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen } from '@testing-library/react';
import RunnersPage from './page';
import { HomerApiError } from '@/lib/api/client';

vi.mock('@/lib/api/queries', () => ({ useRunners: vi.fn(), useRunnerQueue: vi.fn(), useHeartbeat: vi.fn() }));
import { useRunners, useRunnerQueue, useHeartbeat } from '@/lib/api/queries';
vi.mock('@/lib/auth/use-can', () => ({ useCan: vi.fn() }));
import { useCan } from '@/lib/auth/use-can';
import { fakeCapabilities } from '@/lib/auth/capabilities-test-utils';

function mockCan(isAdmin: boolean) {
  vi.mocked(useCan).mockReturnValue(fakeCapabilities(isAdmin));
}
function mockRunners(value: object) {
  vi.mocked(useRunners).mockReturnValue(value as ReturnType<typeof useRunners>);
}
function mockQueue(value: object) {
  vi.mocked(useRunnerQueue).mockReturnValue(value as ReturnType<typeof useRunnerQueue>);
}
function mockHeartbeat(value: object) {
  vi.mocked(useHeartbeat).mockReturnValue(value as ReturnType<typeof useHeartbeat>);
}

const now = Math.floor(Date.now() / 1000);

/** One external instance registered with [version] (undefined = the field the server omits for a non-reporting instance). */
function runnersWithInstance(version?: string | null) {
  return {
    data: { runners: [{ alias: 'workers', kind: 'external', tags: [], concurrency: null, inUse: 0, instances: [
      { instanceId: 'i-1', name: 'host-1', tags: [], concurrency: 1, activeSessions: 0,
        lastSeenAt: now - 5, registeredAt: now - 60, draining: false, version },
    ] }] },
    isLoading: false, error: null,
  };
}

describe('RunnersPage', () => {
  beforeEach(() => {
    mockCan(true);
    mockQueue({ data: { pending: 0, oldestAgeSec: null, byFilter: [] }, isLoading: false, error: null });
    mockHeartbeat({ data: { status: 'ok', version: '1.42.0' }, isLoading: false, error: null });
  });

  it('lists configured runners with kind and permits in use', () => {
    mockRunners({
      data: { runners: [
        { alias: 'local', kind: 'local', tags: ['e2e'], concurrency: 100, inUse: 0, instances: null },
        { alias: 'mac', kind: 'ssh', tags: [], concurrency: 2, inUse: 1, instances: null },
      ] },
      isLoading: false, error: null,
    });
    render(<RunnersPage />);
    expect(screen.getByRole('heading', { name: 'Runners' })).toBeInTheDocument();
    expect(screen.getByText('mac')).toBeInTheDocument();
    expect(screen.getByText('1 / 2')).toBeInTheDocument();
    expect(screen.getByText('0 / 100')).toBeInTheDocument();
  });

  it('shows a dash for the null concurrency a server before 1.44 sends for an unbounded runner', () => {
    mockRunners({
      data: { runners: [{ alias: 'local', kind: 'local', tags: [], concurrency: null, inUse: 3, instances: null }] },
      isLoading: false, error: null,
    });
    render(<RunnersPage />);
    expect(screen.getByText('3 / —')).toBeInTheDocument();
  });

  it('shows each external instance with its name, tags and a draining badge', () => {
    mockRunners({
      data: { runners: [{ alias: 'workers', kind: 'external', tags: [], concurrency: null, inUse: 1, instances: [
        { instanceId: 'i-1', name: 'host-1', tags: ['gpu', 'linux'], concurrency: 2, activeSessions: 1,
          lastSeenAt: now - 5, registeredAt: now - 60, draining: true },
      ] }] },
      isLoading: false, error: null,
    });
    render(<RunnersPage />);
    expect(screen.getByText('host-1')).toBeInTheDocument();
    expect(screen.getByText('gpu, linux')).toBeInTheDocument();
    expect(screen.getByText('Draining')).toBeInTheDocument();
  });

  it('shows the instance version and flags a mismatch with Homer', () => {
    mockRunners(runnersWithInstance('1.41.0'));
    render(<RunnersPage />);
    expect(screen.getByText('1.41.0')).toBeInTheDocument();
    expect(screen.getByLabelText('Runner 1.41.0 differs from Homer 1.42.0')).toBeInTheDocument();
  });

  it('shows no indicator when the instance version matches Homer', () => {
    mockRunners(runnersWithInstance('1.42.0'));
    render(<RunnersPage />);
    expect(screen.getByText('1.42.0')).toBeInTheDocument();
    expect(screen.queryByLabelText(/differs from Homer/)).not.toBeInTheDocument();
  });

  it('shows no indicator when the instance runs the same release as a slim Homer server', () => {
    mockHeartbeat({ data: { status: 'ok', version: '1.42.0-slim' }, isLoading: false, error: null });
    mockRunners(runnersWithInstance('1.42.0'));
    render(<RunnersPage />);
    expect(screen.getByText('1.42.0')).toBeInTheDocument();
    expect(screen.queryByLabelText(/differs from Homer/)).not.toBeInTheDocument();
  });

  it('shows no indicator when a slim instance reports against a plain Homer server', () => {
    mockRunners(runnersWithInstance('1.42.0-slim'));
    render(<RunnersPage />);
    expect(screen.getByText('1.42.0-slim')).toBeInTheDocument();
    expect(screen.queryByLabelText(/differs from Homer/)).not.toBeInTheDocument();
  });

  it('shows no indicator when a slim instance and a slim Homer server report the same release', () => {
    mockHeartbeat({ data: { status: 'ok', version: '1.42.0-slim' }, isLoading: false, error: null });
    mockRunners(runnersWithInstance('1.42.0-slim'));
    render(<RunnersPage />);
    expect(screen.getByText('1.42.0-slim')).toBeInTheDocument();
    expect(screen.queryByLabelText(/differs from Homer/)).not.toBeInTheDocument();
  });

  it('flags a different release against a slim Homer server, naming both versions', () => {
    mockHeartbeat({ data: { status: 'ok', version: '1.42.0-slim' }, isLoading: false, error: null });
    mockRunners(runnersWithInstance('1.41.0'));
    render(<RunnersPage />);
    expect(screen.getByLabelText('Runner 1.41.0 differs from Homer 1.42.0-slim')).toBeInTheDocument();
  });

  it('shows unknown, without an indicator, for an instance that reported no version', () => {
    mockRunners(runnersWithInstance(null));
    render(<RunnersPage />);
    expect(screen.getByText('unknown')).toBeInTheDocument();
    expect(screen.queryByLabelText(/differs from Homer/)).not.toBeInTheDocument();
  });

  it('renders a version carrying markup as inert text', () => {
    mockRunners(runnersWithInstance('<img src=x onerror=alert(1)>'));
    const { container } = render(<RunnersPage />);
    expect(container.querySelector('img')).toBeNull();
    expect(screen.getByText('<img src=x onerror=alert(1)>')).toBeInTheDocument();
  });

  it('shows no indicator while the heartbeat is unavailable', () => {
    mockHeartbeat({ data: undefined, isLoading: false, error: null });
    mockRunners(runnersWithInstance('1.41.0'));
    render(<RunnersPage />);
    expect(screen.getByText('1.41.0')).toBeInTheDocument();
    expect(screen.queryByLabelText(/differs from Homer/)).not.toBeInTheDocument();
  });

  it('says so when no external instance is registered and nothing is pending', () => {
    mockRunners({ data: { runners: [
      { alias: 'workers', kind: 'external', tags: [], concurrency: null, inUse: 0, instances: [] },
    ] }, isLoading: false, error: null });
    render(<RunnersPage />);
    expect(screen.getByText('No external runner instances registered.')).toBeInTheDocument();
    expect(screen.getByText('No pending claims.')).toBeInTheDocument();
  });

  it('shows the queue breakdown by filter', () => {
    mockRunners({ data: { runners: [] }, isLoading: false, error: null });
    mockQueue({ data: { pending: 3, oldestAgeSec: 42, byFilter: [
      { filter: { alias: 'mac', tags: null }, pending: 2, oldestAgeSec: 42 },
      { filter: { alias: null, tags: ['gpu'] }, pending: 1, oldestAgeSec: 7 },
    ] }, isLoading: false, error: null });
    render(<RunnersPage />);
    expect(screen.getByText('runner mac')).toBeInTheDocument();
    expect(screen.getByText('tags gpu')).toBeInTheDocument();
    expect(screen.getByText('42 s')).toBeInTheDocument();
  });

  it('shows an error banner when the runner query fails', () => {
    mockRunners({ data: undefined, isLoading: false, error: new Error('boom') });
    render(<RunnersPage />);
    expect(screen.getByText(/failed to load runners: boom/i)).toBeInTheDocument();
  });

  it.each([
    ['an auth rejection', new HomerApiError('x', { status: 401, statusText: 'Unauthorized' }), /The API rejected the request — sign in/],
    ['a 404', new HomerApiError('x', { status: 404, statusText: 'Not Found' }), /Failed to load runners: Not found\./],
    ['a timeout', Object.assign(new HomerApiError('x'), { failure: 'timeout' as const }), /did not answer in time/],
    ['an error carrying no message', new Error(''), /Failed to load runners: Unknown error/],
  ])('shows the failed runner load as an alert on %s', (_case, error, message) => {
    mockRunners({ data: undefined, isLoading: false, error });
    render(<RunnersPage />);
    expect(screen.getByRole('alert')).toHaveTextContent(message);
  });

  it('shows the failed claim queue load as its own alert', () => {
    mockRunners({ data: { runners: [] }, isLoading: false, error: null });
    mockQueue({
      data: undefined,
      isLoading: false,
      error: new HomerApiError('x', { status: 401, statusText: 'Unauthorized' }),
    });
    render(<RunnersPage />);
    expect(screen.getByRole('alert')).toHaveTextContent(
      /Failed to load the claim queue: The API rejected the request — sign in/,
    );
  });

  it('keeps the API error message and token out of both load alerts', () => {
    const error = new HomerApiError('boom at /api/v1/runners?token=tok-secret', {
      status: 500,
      statusText: 'Internal Server Error',
    });
    mockRunners({ data: undefined, isLoading: false, error });
    mockQueue({ data: undefined, isLoading: false, error });
    render(<RunnersPage />);

    const alerts = screen.getAllByRole('alert');
    expect(alerts).toHaveLength(2);
    for (const alert of alerts) {
      expect(alert.textContent).not.toContain('tok-secret');
      expect(alert.textContent).not.toContain('/api/v1/runners');
      expect(alert.textContent).toContain('HTTP 500 Internal Server Error');
    }
  });

  it('refuses a non-admin and disables both queries', () => {
    mockCan(false);
    mockRunners({ data: undefined, isLoading: false, error: null });
    render(<RunnersPage />);
    expect(screen.getByText('You don’t have access to this page.')).toBeInTheDocument();
    expect(screen.queryByRole('heading', { name: 'Runners' })).not.toBeInTheDocument();
    expect(useRunners).toHaveBeenCalledWith(false);
    expect(useRunnerQueue).toHaveBeenCalledWith(false);
  });
});
