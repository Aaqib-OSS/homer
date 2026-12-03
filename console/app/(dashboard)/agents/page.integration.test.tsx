import { describe, it, expect, vi, afterEach } from 'vitest';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import AgentsPage from './page';
import { setActiveToken } from '@/lib/instances/store';
import { fakeApi, Reply, type Routes } from '@/test/fake-api';
import { admin, agentInfo, agentsList } from '@/test/fixtures';
import { openAt, router } from '@/test/navigation';
import { renderWithProviders } from '@/test/render';
import type { AgentInput } from '@/types/homer';

// Bearer auth, as the root layout injects it before app-config loads: the client sends the token.
vi.hoisted(() => {
  Object.assign(window, { __HOMER_CONFIG__: { apiBaseUrl: 'http://homer.test', authEnabled: true, authMode: 'bearer' } });
});
vi.mock('next/navigation', () => import('@/test/navigation'));

let api: ReturnType<typeof fakeApi>;

function openAgents(routes: Routes) {
  setActiveToken('test-token');
  api = fakeApi({
    'GET /api/v1/auth/me': admin(),
    'GET /api/v1/agents/load-errors': { errors: [], truncated: 0 },
    ...routes,
  });
  openAt('/agents');
  return renderWithProviders(<AgentsPage />, { auth: true });
}

function input(paramName: string, src: AgentInput['src']): AgentInput {
  return { paramName, envName: paramName.toUpperCase(), src, type: 'string', required: true, transformer: { type: 'pass' } };
}

afterEach(() => {
  expect(api.unhandled).toEqual([]);
});

describe('AgentsPage through the API client', () => {
  it('renders the agents the endpoint returns, sorted by name', async () => {
    openAgents({ 'GET /api/v1/agents': agentsList([agentInfo({ name: 'zeta' }), agentInfo({ name: 'alpha' })]) });

    const names = (await screen.findAllByRole('link', { name: /^(alpha|zeta)$/ })).map((link) => link.textContent);
    expect(names).toEqual(['alpha', 'zeta']);
    expect(api.sent('GET', '/api/v1/agents')[0].headers.get('Authorization')).toBe('Bearer test-token');
  });

  it('shows the load errors an admin is sent', async () => {
    openAgents({
      'GET /api/v1/agents': agentsList([]),
      'GET /api/v1/agents/load-errors': { errors: ['broken/agent.yaml: bad yaml'], truncated: 0 },
    });

    expect(await screen.findByText('broken/agent.yaml: bad yaml')).toBeInTheDocument();
  });

  it('neither offers Reload nor asks for load errors when /auth/me reports no admin', async () => {
    openAgents({
      'GET /api/v1/auth/me': admin({ role: null, grants: [{ agents: ['*'], actions: ['read', 'run'] }] }),
      'GET /api/v1/agents': agentsList([agentInfo({ name: 'deploy' })]),
    });

    await screen.findByRole('link', { name: 'deploy' });
    await waitFor(() => expect(api.sent('GET', '/api/v1/auth/me')).toHaveLength(1));
    expect(screen.queryByRole('button', { name: 'Reload' })).not.toBeInTheDocument();
    expect(api.sent('GET', '/api/v1/agents/load-errors')).toEqual([]);
  });

  it('reloads with a POST, shows what changed, and refetches the agents', async () => {
    openAgents({
      'GET /api/v1/agents': agentsList([agentInfo({ name: 'deploy' })]),
      'POST /api/v1/agents/reload': { added: ['fresh'], updated: [], removed: [], errors: [] },
    });
    const user = userEvent.setup();

    await user.click(await screen.findByRole('button', { name: 'Reload' }));

    expect(await screen.findByText('Reloaded — 1 added · 0 updated · 0 removed')).toBeInTheDocument();
    expect(api.sent('POST', '/api/v1/agents/reload')).toHaveLength(1);
    await waitFor(() => expect(api.sent('GET', '/api/v1/agents')).toHaveLength(2));
  });

  it('starts a run with its query and body inputs, then opens the new process', async () => {
    openAgents({
      'GET /api/v1/agents': agentsList([agentInfo({ name: 'deploy', inputs: [input('branch', 'query'), input('version', 'body')] })]),
      'POST /api/v1/agent/deploy': { processId: 42 },
    });
    const user = userEvent.setup();

    await user.click(await screen.findByRole('button', { name: 'Run agent deploy' }));
    const dialog = await screen.findByRole('dialog');
    await user.type(within(dialog).getByPlaceholderText('Enter branch'), 'main');
    await user.type(within(dialog).getByPlaceholderText('Enter version'), '1.2.3');
    await user.click(within(dialog).getByRole('button', { name: 'Run Agent' }));

    await waitFor(() => expect(router.push).toHaveBeenCalledWith('/processes/42'));
    const [run] = api.sent('POST', '/api/v1/agent/deploy');
    expect(run.query.toString()).toBe('branch=main');
    expect(run.body).toEqual({ version: '1.2.3' });
    expect(run.headers.get('Content-Type')).toBe('application/json');
  });

  it('says why the agents failed to load', async () => {
    openAgents({ 'GET /api/v1/agents': new Reply(500) });

    expect(await screen.findByText('Failed to load agents: API request failed: Internal Server Error')).toBeInTheDocument();
  });
});
