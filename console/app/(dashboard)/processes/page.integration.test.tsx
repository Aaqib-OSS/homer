import { describe, it, expect, vi, afterEach } from 'vitest';
import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import ProcessesPage from './page';
import { setActiveToken } from '@/lib/instances/store';
import { fakeApi, Reply, type Route } from '@/test/fake-api';
import { admin, agentInfo, agentsList, health, processInfo, processList } from '@/test/fixtures';
import { openAt } from '@/test/navigation';
import { renderWithProviders } from '@/test/render';

// Bearer auth, as the root layout injects it before app-config loads: the client sends the token.
vi.hoisted(() => {
  Object.assign(window, { __HOMER_CONFIG__: { apiBaseUrl: 'http://homer.test', authEnabled: true, authMode: 'bearer' } });
});
vi.mock('next/navigation', () => import('@/test/navigation'));

let api: ReturnType<typeof fakeApi>;

function openList(href: string, list: Route) {
  setActiveToken('test-token');
  api = fakeApi({
    'GET /api/v1/auth/me': admin(),
    'GET /api/v1/health': health(),
    'GET /api/v1/agents': agentsList([agentInfo({ name: 'deploy' })]),
    'GET /api/v1/status/all': list,
  });
  openAt(href);
  return renderWithProviders(<ProcessesPage />, { auth: true });
}

/** The query string of each list request, in the order they were sent. */
function listQueries(): string[] {
  return api.sent('GET', '/api/v1/status/all').map((r) => r.query.toString());
}

afterEach(() => {
  expect(api.unhandled).toEqual([]);
});

describe('ProcessesPage through the API client', () => {
  it('renders the page of runs the list endpoint returns', async () => {
    openList(
      '/processes',
      processList([processInfo({ id: 5, agentName: 'deploy' }), processInfo({ id: 6, agentName: 'build' })], {
        total: 2,
      }),
    );

    expect((await screen.findAllByRole('link', { name: 'Open process 5 details' }))[0]).toHaveAttribute(
      'href',
      '/processes/5',
    );
    expect(screen.getAllByRole('link', { name: 'Open process 6 details' }).length).toBeGreaterThan(0);
    expect(screen.getByText('Showing 1 to 2 of 2 processes')).toBeInTheDocument();
  });

  it('asks for the first page newest first, with the bearer token and the CSRF header', async () => {
    openList('/processes', processList([]));
    await screen.findByText('No processes found');

    expect(listQueries()).toEqual(['order=desc&limit=50&offset=0']);
    const [request] = api.sent('GET', '/api/v1/status/all');
    expect(request.origin).toBe('http://homer.test');
    expect(request.headers.get('Authorization')).toBe('Bearer test-token');
    expect(request.headers.get('X-Homer-CSRF')).toBe('1');
  });

  it('sends the filters in the address as list query parameters', async () => {
    openList('/processes?status=FAILED,KILLED&agent=deploy&tag=mr:15,env:prod&order=asc&offset=50', processList([]));
    await screen.findByText('No processes found');

    expect(listQueries()).toEqual([
      'types=FAILED%2CKILLED&agentName=deploy&tag=mr%3A15&tag=env%3Aprod&order=asc&limit=50&offset=50',
    ]);
  });

  it('refetches with the status a click on its filter adds', async () => {
    openList('/processes', processList([]));
    await screen.findByText('No processes found');
    const user = userEvent.setup();

    await user.click(screen.getByText('FAILED'));

    await waitFor(() => expect(listQueries()).toContain('types=FAILED&order=desc&limit=50&offset=0'));
  });

  it('fetches one flow summary per root row in the roots view', async () => {
    openList('/processes?view=roots', (request: { query: URLSearchParams }) =>
      request.query.has('rootProcessId')
        ? processList([processInfo({ id: 11 }), processInfo({ id: 12 })], { total: 2, limit: 100 })
        : processList([processInfo({ id: 5 })]),
    );

    expect((await screen.findAllByText('2 runs')).length).toBeGreaterThan(0);
    expect(listQueries()).toEqual(
      expect.arrayContaining(['roots=true&order=desc&limit=50&offset=0', 'rootProcessId=5&order=desc&limit=100&offset=0']),
    );
  });

  it('shows the HTTP status of a failed list request', async () => {
    openList('/processes', new Reply(500, { error: 'boom' }));

    expect(await screen.findByRole('alert')).toHaveTextContent(
      'Failed to load processes: The API request failed with HTTP 500 Internal Server Error.',
    );
  });
});
