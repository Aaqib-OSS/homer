import { describe, it, expect, vi } from 'vitest';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import AgentsPage from './page';
import { Reply, type Routes } from '@/test/fake-api';
import { admin, agentInfo, agentsList } from '@/test/fixtures';
import { openAt, router } from '@/test/navigation';
import { renderWithProviders } from '@/test/render';
import { TEST_TOKEN } from '@/test/runtime-config';
import { signedInApi } from '@/test/signed-in-api';
import type { AgentInput } from '@/types/homer';

// Per file: Vitest hoists vi.hoisted / vi.mock above this file's imports only, and the config must precede app-config.
await vi.hoisted(async () => (await import('@/test/runtime-config')).injectBearerConfig());
vi.mock('next/navigation', () => import('@/test/navigation'));

let api: ReturnType<typeof signedInApi>;

function openAgents(routes: Routes) {
  api = signedInApi({
    'GET /api/v1/agents/load-errors': { errors: [], truncated: 0 },
    ...routes,
  });
  openAt('/agents');
  return renderWithProviders(<AgentsPage />, { auth: true });
}

function input(paramName: string, src: AgentInput['src']): AgentInput {
  return { paramName, envName: paramName.toUpperCase(), src, type: 'string', required: true, transformer: { type: 'pass' } };
}

describe('AgentsPage through the API client', () => {
  it('renders the agents the endpoint returns, sorted by name', async () => {
    openAgents({ 'GET /api/v1/agents': agentsList([agentInfo({ name: 'zeta' }), agentInfo({ name: 'alpha' })]) });

    const names = (await screen.findAllByRole('link', { name: /^(alpha|zeta)$/ })).map((link) => link.textContent);
    expect(names).toEqual(['alpha', 'zeta']);
    expect(api.sent('GET', '/api/v1/agents')[0].headers.get('Authorization')).toBe(`Bearer ${TEST_TOKEN}`);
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

    expect(
      await screen.findByText('Failed to load agents: The API request failed with HTTP 500 Internal Server Error.'),
    ).toBeInTheDocument();
  });
});
