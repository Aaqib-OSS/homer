import { describe, it, expect, vi, afterEach } from 'vitest';
import { act, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import ProcessDetailPage from './page';
import { setActiveToken } from '@/lib/instances/store';
import { fakeApi, HANG, Reply, type Route, type Routes } from '@/test/fake-api';
import { admin, execution, processInfo, processList, questionsList, runMessages } from '@/test/fixtures';
import { openAt, router } from '@/test/navigation';
import { renderWithProviders } from '@/test/render';
import type { ProcessInfo } from '@/types/homer';

// Bearer auth, as the root layout injects it before app-config loads: the client sends the token.
vi.hoisted(() => {
  Object.assign(window, { __HOMER_CONFIG__: { apiBaseUrl: 'http://homer.test', authEnabled: true, authMode: 'bearer' } });
});
vi.mock('next/navigation', () => import('@/test/navigation'));

// React's `use()` reads a settled promise's status and value synchronously, as Next.js leaves its params.
function settledParams(id: string): Promise<{ id: string }> {
  return Object.assign(Promise.resolve({ id }), { status: 'fulfilled', value: { id } });
}

let api: ReturnType<typeof fakeApi>;

function openRun(run: Route, routes: Routes = {}) {
  setActiveToken('test-token');
  api = fakeApi({
    'GET /api/v1/auth/me': admin(),
    'GET /api/v1/status/7': run,
    'GET /api/v1/status/all': processList([]),
    'GET /api/v1/questions': questionsList([]),
    'GET /api/v1/status/7/messages': runMessages([]),
    // A run with no LangGraph step: the probe Resume needs finds no graph.
    'GET /api/v1/processes/7/langgraph': new Reply(404),
    ...routes,
  });
  openAt('/processes/7');
  return renderWithProviders(<ProcessDetailPage params={settledParams('7')} />, { auth: true });
}

afterEach(() => {
  expect(api.unhandled).toEqual([]);
});

describe('ProcessDetailPage through the API client', () => {
  it('renders the run the status endpoint returns', async () => {
    openRun(
      processInfo({
        id: 7,
        agentName: 'deploy',
        executions: [execution({ label: 'checkout' }), execution({ label: 'publish', resultCode: 2 })],
      }),
    );

    expect(await screen.findByRole('heading', { name: 'Process 7' })).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'deploy' })).toHaveAttribute('href', '/agents/deploy');
    expect(screen.getByText('checkout')).toBeInTheDocument();
    expect(screen.getByText('publish')).toBeInTheDocument();
    expect(screen.getByText('Status Timeline')).toBeInTheDocument();
  });

  it('asks for the run, its children and its flow, each with the bearer token', async () => {
    openRun(processInfo({ id: 7 }));
    await screen.findByRole('heading', { name: 'Process 7' });

    await waitFor(() => expect(api.sent('GET', '/api/v1/status/all')).toHaveLength(2));
    const lists = api.sent('GET', '/api/v1/status/all').map((r) => r.query.toString());
    expect(lists).toEqual(
      expect.arrayContaining([
        'parentProcessId=7&order=asc&limit=20&offset=0',
        'rootProcessId=7&order=asc&limit=500&offset=0',
      ]),
    );
    expect(api.sent('GET', '/api/v1/questions')[0].query.toString()).toBe('processId=7');
    for (const request of api.requests) {
      expect(request.origin).toBe('http://homer.test');
      expect(request.headers.get('Authorization')).toBe('Bearer test-token');
    }
  });

  it('says the run does not exist when the status endpoint answers 404', async () => {
    openRun(new Reply(404, { error: 'not found' }));

    expect(await screen.findByRole('alert')).toHaveTextContent(
      'Failed to load the process: Process 7 does not exist, or you cannot see it.',
    );
  });

  it('kills the run with a DELETE and shows the status the refetch returns', async () => {
    let status: ProcessInfo['status'] = 'WORKING';
    openRun(() => processInfo({ id: 7, status }), {
      'DELETE /api/v1/kill/7': () => {
        status = 'KILLED';
        return { status };
      },
    });
    const user = userEvent.setup();

    await user.click(await screen.findByRole('button', { name: 'Kill process 7' }));
    await user.click(screen.getByRole('button', { name: 'Kill Process' }));

    await waitFor(() => expect(api.sent('DELETE', '/api/v1/kill/7')).toHaveLength(1));
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Kill process 7' })).not.toBeInTheDocument());
    expect(api.sent('GET', '/api/v1/status/7').length).toBeGreaterThan(1);
  });

  it('opens the new run after a retry', async () => {
    openRun(processInfo({ id: 7, status: 'FAILED' }), {
      'POST /api/v1/processes/7/retry': { processId: 8 },
    });
    const user = userEvent.setup();

    await user.click(await screen.findByRole('button', { name: 'Retry process 7' }));

    await waitFor(() => expect(router.push).toHaveBeenCalledWith('/processes/8'));
    expect(api.sent('POST', '/api/v1/processes/7/retry')).toHaveLength(1);
  });

  it('gives up on a backend that never answers once the client timeout passes', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    try {
      openRun(HANG);
      expect(screen.getByText('Loading process details...')).toBeInTheDocument();

      await act(() => vi.advanceTimersByTimeAsync(30_000));

      expect(await screen.findByRole('alert')).toHaveTextContent(
        'The Homer API at http://homer.test did not answer in time',
      );
    } finally {
      vi.useRealTimers();
    }
  });
});
