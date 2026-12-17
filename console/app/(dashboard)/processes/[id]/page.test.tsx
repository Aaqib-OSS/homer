import { describe, it, expect, vi, beforeEach } from 'vitest';
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import fc from 'fast-check';
import { toArtifactApiPath } from '@/lib/utils/download';
import { HomerApiError } from '@/lib/api/client';
import { API_REJECTED } from '@/lib/api/errors';
import { parseProcessId } from '@/lib/utils/process';
import { openAt, router } from '@/test/navigation';
import ProcessDetailPage from './page';
import type { ProcessInfo } from '@/types/homer';

// Children that pull query hooks / auth context / Radix state irrelevant
// to the execution-ordering behavior under test.
vi.mock('@/components/questions/question-panel', () => ({
  QuestionPanel: () => null,
}));
vi.mock('@/components/messages/run-message-panel', () => ({
  RunMessagePanel: ({ process }: { process: { id: number; status: string } }) => (
    <div data-testid="run-message-panel">{`${process.id}:${process.status}`}</div>
  ),
}));
// Every capability is granted, so the real `ProcessActions` renders its buttons
// and the page's own kill / retry / resume wiring is what the tests below drive.
vi.mock('@/lib/auth/use-can', () => ({
  useCan: () => ({
    isAdmin: true,
    can: () => true,
    canSeeProcess: () => true,
    canKillProcess: () => true,
    canRetryProcess: () => true,
  }),
}));
// Captures the picker's onSelect so a test can pick an artifact without the dialog.
const pickerSelect = vi.hoisted(() => ({ current: null as ((path: string | null) => void) | null }));
vi.mock('@/components/processes/artifact-picker-dialog', () => ({
  ArtifactPickerDialog: ({ onSelect }: { onSelect: (path: string | null) => void }) => {
    pickerSelect.current = onSelect;
    return null;
  },
}));

const useProcessMock = vi.hoisted(() => vi.fn());
const downloadMock = vi.hoisted(() => vi.fn());
const useProcessesMock = vi.hoisted(() => vi.fn());
// The Flow section's own query, so a perhaps-deep subtree is not queried here.
const flowUseProcessesMock = vi.hoisted(() => vi.fn());

vi.mock('@/components/processes/flow-section', () => ({
  FlowSection: ({ processId, rootAgentName }: { processId: number; rootAgentName: string }) => {
    const { data } = flowUseProcessesMock({ rootProcessId: processId, order: 'asc' });
    return (
      <section aria-label="Flow section">
        Flow of {processId} as {rootAgentName}
        {data ? `: ${data.total} runs` : ''}
      </section>
    );
  },
}));

// The kill / retry / resume mutations the shared run-actions hook reads, so a test
// can make one resolve, refuse, or assert the id it was called with.
const mutations = vi.hoisted(() => ({
  kill: { mutateAsync: vi.fn(), isPending: false, isError: false, error: null as unknown },
  retry: { mutateAsync: vi.fn(), isPending: false, isError: false, error: null as unknown },
  resume: { mutateAsync: vi.fn(), isPending: false, isError: false, error: null as unknown },
}));
const langGraphMock = vi.hoisted(() => vi.fn());

vi.mock('@/lib/api/queries', () => ({
  useProcess: useProcessMock,
  useProcesses: useProcessesMock,
  useKillProcess: () => mutations.kill,
  useRetryProcess: () => mutations.retry,
  useResumeProcess: () => mutations.resume,
  useProcessLangGraph: langGraphMock,
  useDownloadArtifact: () => ({ mutateAsync: downloadMock, isPending: false }),
}));

beforeEach(() => {
  for (const mutation of Object.values(mutations)) {
    mutation.mutateAsync.mockReset();
    mutation.isPending = false;
    mutation.isError = false;
    mutation.error = null;
  }
  langGraphMock.mockReturnValue({ data: null });
});

vi.mock('next/navigation', () => import('@/test/navigation'));

vi.mock('@/lib/hooks/use-now', () => ({
  useNow: () => 1_700_000_100,
}));

// Pre-attaches the {status, value} fields React's `use()` reads synchronously, like Next.js's params.
function fulfilledParams(id: string): Promise<{ id: string }> {
  const p = Promise.resolve({ id }) as Promise<{ id: string }> & {
    status?: string;
    value?: { id: string };
  };
  p.status = 'fulfilled';
  p.value = { id };
  return p;
}

const runningProcess: ProcessInfo = {
  id: 7,
  status: 'WORKING',
  agentName: 'demo',
  history: [{ timestamp: 1_700_000_000, status: 'WORKING' }],
  executions: [
    {
      label: 'first-cmd',
      start: 1_700_000_000,
      end: 1_700_000_010,
      resultCode: 0,
      stdOut: null,
      stdErr: null,
      errMsg: null,
    },
    {
      label: 'second-cmd',
      start: 1_700_000_010,
      end: 1_700_000_020,
      resultCode: 0,
      stdOut: null,
      stdErr: null,
      errMsg: null,
    },
  ],
  currentCommand: 'third-cmd',
  currentCommandStart: 1_700_000_020,
  purgeAt: null,
};

describe('ProcessDetailPage execution ordering', () => {
  beforeEach(() => {
    useProcessMock.mockReturnValue({ data: runningProcess });
    useProcessesMock.mockReturnValue({ data: { processes: [], total: 0, offset: 0, limit: 20 } });
    flowUseProcessesMock.mockReset();
    flowUseProcessesMock.mockReturnValue({ data: undefined });
  });

  it('renders executions in run order with the running command last', () => {
    render(<ProcessDetailPage params={fulfilledParams('7')} />);

    const first = screen.getByText('first-cmd');
    const second = screen.getByText('second-cmd');
    const running = screen.getByText('third-cmd');

    expect(
      first.compareDocumentPosition(second) & Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy();
    expect(
      second.compareDocumentPosition(running) & Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy();
    expect(screen.getByText('Running...')).toBeInTheDocument();
  });

  it('renders the message panel with the run\'s id and status', () => {
    render(<ProcessDetailPage params={fulfilledParams('7')} />);
    expect(screen.getByTestId('run-message-panel')).toHaveTextContent(`7:${runningProcess.status}`);
  });

  it('shows only the running command box when nothing has finished yet', () => {
    useProcessMock.mockReturnValue({
      data: { ...runningProcess, executions: [] },
    });
    render(<ProcessDetailPage params={fulfilledParams('7')} />);

    expect(screen.getByText('third-cmd')).toBeInTheDocument();
    expect(screen.queryByText('No executions yet')).not.toBeInTheDocument();
  });

  describe('run cost and Langfuse trace link', () => {
    it('shows the billed cost from the status API', () => {
      useProcessMock.mockReturnValue({
        data: { ...runningProcess, costUsd: 0.1234 },
      });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(screen.getByText('$0.1234')).toBeInTheDocument();
    });

    it('omits the cost when the run never billed anything', () => {
      useProcessMock.mockReturnValue({ data: { ...runningProcess, costUsd: 0 } });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(screen.queryByText(/^\$/)).not.toBeInTheDocument();
    });

    it('links to the Langfuse trace when the server supplied a URL', () => {
      useProcessMock.mockReturnValue({
        data: { ...runningProcess, langfuseTraceUrl: 'https://lf.test/project/p1/traces/abc' },
      });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      const link = screen.getByRole('link', { name: /langfuse trace/i });
      expect(link).toHaveAttribute('href', 'https://lf.test/project/p1/traces/abc');
    });

    it('omits the trace link when the server did not supply one', () => {
      useProcessMock.mockReturnValue({ data: { ...runningProcess, langfuseTraceUrl: null } });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(screen.queryByRole('link', { name: /langfuse trace/i })).not.toBeInTheDocument();
    });

    it('labels a proxy-priced cost', () => {
      useProcessMock.mockReturnValue({ data: { ...runningProcess, costUsd: 0.18, costSource: 'session' } });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(screen.getByText('proxy')).toBeInTheDocument();
    });

    it('labels a CLI-estimated cost and explains it', () => {
      useProcessMock.mockReturnValue({ data: { ...runningProcess, costUsd: 0.18, costSource: 'cli' } });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      const label = screen.getByText('CLI estimate');
      expect(label).toHaveAttribute('title', expect.stringMatching(/Claude CLI/));
    });

    it('labels a mixed-source cost', () => {
      useProcessMock.mockReturnValue({ data: { ...runningProcess, costUsd: 0.18, costSource: 'mixed' } });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(screen.getByText('mixed')).toBeInTheDocument();
    });

    it('treats a missing costSource as a CLI estimate', () => {
      useProcessMock.mockReturnValue({ data: { ...runningProcess, costUsd: 0.18 } });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(screen.getByText('CLI estimate')).toBeInTheDocument();
    });
  });

  describe('parent and child runs', () => {
    it('links to the parent run when the process has one', () => {
      useProcessMock.mockReturnValue({ data: { ...runningProcess, parentProcessId: 3 } });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(screen.getByRole('link', { name: 'Parent run #3' })).toHaveAttribute('href', '/processes/3');
    });

    it('shows no parent link at the root of a flow', () => {
      useProcessMock.mockReturnValue({ data: { ...runningProcess, parentProcessId: null } });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(screen.queryByRole('link', { name: /parent run/i })).not.toBeInTheDocument();
    });

    it('queries the direct children of this run', () => {
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(useProcessesMock).toHaveBeenCalledWith(expect.objectContaining({ parentProcessId: 7 }), true);
    });

    it('does not query children for a non-numeric route id', () => {
      useProcessMock.mockReturnValue({ data: undefined });
      render(<ProcessDetailPage params={fulfilledParams('abc')} />);
      expect(useProcessesMock).toHaveBeenCalledWith(expect.objectContaining({ parentProcessId: 0 }), false);
    });

    it('lists child runs with links and offers the full list when truncated', () => {
      useProcessMock.mockReturnValue({ data: { ...runningProcess, rootProcessId: 3 } });
      useProcessesMock.mockReturnValue({
        data: {
          processes: [
            { ...runningProcess, id: 8, agentName: 'child-a', status: 'FINISHED', parentProcessId: 7 },
            { ...runningProcess, id: 9, agentName: 'child-b', status: 'WORKING', parentProcessId: 7 },
          ],
          total: 25,
          offset: 0,
          limit: 20,
        },
      });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);

      expect(screen.getByText('Child runs')).toBeInTheDocument();
      expect(screen.getByRole('link', { name: 'Open child process 8 details' })).toHaveAttribute('href', '/processes/8');
      expect(screen.getByText('child-b')).toBeInTheDocument();
      expect(screen.getByRole('link', { name: 'View all 25 child runs' })).toHaveAttribute(
        'href',
        '/processes?parent=7',
      );
    });

    it('omits the child runs card when the run has no children', () => {
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(screen.queryByText('Child runs')).not.toBeInTheDocument();
    });
  });

  describe('flow view', () => {
    it('shows the Flow section for a root instead of the capped children card', () => {
      useProcessMock.mockReturnValue({
        data: { ...runningProcess, parentProcessId: null, rootProcessId: null },
      });
      useProcessesMock.mockReturnValue({
        data: {
          processes: [{ ...runningProcess, id: 8, parentProcessId: 7 }],
          total: 25,
          offset: 0,
          limit: 20,
        },
      });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);

      expect(screen.getByLabelText('Flow section')).toHaveTextContent('Flow of 7 as demo');
      expect(screen.queryByText('Child runs')).not.toBeInTheDocument();
      expect(screen.queryByRole('link', { name: 'View all 25 child runs' })).not.toBeInTheDocument();
    });

    it('queries the whole flow for a root', () => {
      useProcessMock.mockReturnValue({
        data: { ...runningProcess, parentProcessId: null, rootProcessId: null },
      });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(flowUseProcessesMock).toHaveBeenCalledWith({ rootProcessId: 7, order: 'asc' });
    });

    it('shows the children card, not the Flow section, for a descendant', () => {
      useProcessMock.mockReturnValue({ data: { ...runningProcess, rootProcessId: 3 } });
      useProcessesMock.mockReturnValue({
        data: {
          processes: [{ ...runningProcess, id: 8, parentProcessId: 7 }],
          total: 1,
          offset: 0,
          limit: 20,
        },
      });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);

      expect(screen.getByText('Child runs')).toBeInTheDocument();
      expect(screen.queryByLabelText('Flow section')).not.toBeInTheDocument();
    });

    it('links to the root run when this run is a descendant', () => {
      useProcessMock.mockReturnValue({
        data: { ...runningProcess, parentProcessId: 3, rootProcessId: 3 },
      });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(screen.getByRole('link', { name: 'Root run #3' })).toHaveAttribute(
        'href',
        '/processes/3',
      );
    });

    it('shows no root link on the root itself', () => {
      useProcessMock.mockReturnValue({
        data: { ...runningProcess, parentProcessId: null, rootProcessId: null },
      });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(screen.queryByRole('link', { name: /root run/i })).not.toBeInTheDocument();
    });
  });

  describe('agent name link', () => {
    it('links the header agent name to its agent detail page', () => {
      useProcessMock.mockReturnValue({ data: { ...runningProcess, agentName: 'triage-decision' } });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(screen.getByRole('link', { name: 'triage-decision' })).toHaveAttribute(
        'href',
        '/agents/triage-decision',
      );
    });

    it('encodes agent names that need it in the link target', () => {
      useProcessMock.mockReturnValue({ data: { ...runningProcess, agentName: 'team/reviewer v2' } });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(screen.getByRole('link', { name: 'team/reviewer v2' })).toHaveAttribute(
        'href',
        '/agents/team%2Freviewer%20v2',
      );
    });

    it('shows the agent group beside the agent link', () => {
      useProcessMock.mockReturnValue({ data: { ...runningProcess, group: 'Platform' } });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(screen.getByText('Platform')).toBeInTheDocument();
    });

    it('renders no group label for an ungrouped agent', () => {
      useProcessMock.mockReturnValue({ data: { ...runningProcess, group: null } });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);
      expect(screen.queryByText('Platform')).not.toBeInTheDocument();
      expect(screen.queryByText('group')).not.toBeInTheDocument();
    });
  });

  describe('failure reason', () => {
    const REASON =
      'Lock skip (lockStrategy.onCollision: SKIP_CURRENT): another run still holds this agent’s lock, so this run never started.';

    it('explains why a FAILED run never started', () => {
      useProcessMock.mockReturnValue({
        data: { ...runningProcess, status: 'FAILED', executions: [], failureReason: REASON },
      });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);

      expect(screen.getByText('Failed before it started')).toBeInTheDocument();
      // The detail form carries the whole reason, untruncated.
      expect(screen.getByText(REASON)).toBeInTheDocument();
    });

    it('shows no failure box for a run the server stored no reason for', () => {
      useProcessMock.mockReturnValue({
        data: { ...runningProcess, status: 'FAILED', executions: [], failureReason: null },
      });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);

      expect(screen.queryByText('Failed before it started')).not.toBeInTheDocument();
    });
  });

  describe('refused run actions', () => {
    beforeEach(() => {
      useProcessMock.mockReturnValue({ data: runningProcess });
    });

    // A run the caller may not kill and one it cannot see read alike (ADR-0038).
    it.each([
      ['Kill', 'kill'],
      ['Retry', 'retry'],
      ['Resume', 'resume'],
    ] as const)('shows a refused %s as an alert naming the action', (action, key) => {
      mutations[key].isError = true;
      mutations[key].error = new HomerApiError('x', { status: 403, statusText: 'Forbidden' });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);

      expect(screen.getByRole('alert')).toHaveTextContent(`${action} failed: ${API_REJECTED}`);
    });

    it('keeps the API error message, URL and token out of the alert', () => {
      mutations.retry.isError = true;
      mutations.retry.error = new HomerApiError('boom at /api/v1/retry/7?token=tok-secret', {
        status: 500,
        statusText: 'Internal Server Error',
      });
      render(<ProcessDetailPage params={fulfilledParams('7')} />);

      const alert = screen.getByRole('alert');
      expect(alert).toHaveTextContent('Retry failed: The API request failed with HTTP 500 Internal Server Error.');
      expect(alert.textContent).not.toContain('tok-secret');
    });
  });

  describe('kill flow from the Kill button', () => {
    beforeEach(() => {
      useProcessMock.mockReturnValue({ data: runningProcess });
      useProcessesMock.mockReturnValue({ data: { processes: [], total: 0, offset: 0, limit: 20 } });
      flowUseProcessesMock.mockReturnValue({ data: undefined });
    });

    it('asks before killing and kills this run only on confirm', async () => {
      mutations.kill.mutateAsync.mockResolvedValue(undefined);
      render(<ProcessDetailPage params={fulfilledParams('7')} />);

      fireEvent.click(screen.getByRole('button', { name: 'Kill process 7' }));
      expect(screen.getByText(/kill process 7\?/i)).toBeInTheDocument();

      fireEvent.click(screen.getByRole('button', { name: 'Kill Process' }));
      await vi.waitFor(() => expect(mutations.kill.mutateAsync).toHaveBeenCalledWith(7));
      // Closed on success, so a stale confirmation is not left open.
      await vi.waitFor(() => expect(screen.queryByText('Confirm Kill Process')).toBeNull());
    });

    it('closes the dialog on a refused kill so the alert is readable', async () => {
      const refusal = new HomerApiError('x', { status: 403, statusText: 'Forbidden' });
      mutations.kill.mutateAsync.mockRejectedValue(refusal);
      mutations.kill.isError = true;
      mutations.kill.error = refusal;
      const log = vi.spyOn(console, 'error').mockImplementation(() => {});
      render(<ProcessDetailPage params={fulfilledParams('7')} />);

      fireEvent.click(screen.getByRole('button', { name: 'Kill process 7' }));
      fireEvent.click(screen.getByRole('button', { name: 'Kill Process' }));

      await vi.waitFor(() => expect(mutations.kill.mutateAsync).toHaveBeenCalledWith(7));
      await vi.waitFor(() => expect(screen.queryByText('Confirm Kill Process')).toBeNull());
      expect(screen.getByRole('alert')).toHaveTextContent(`Kill failed: ${API_REJECTED}`);
      log.mockRestore();
    });
  });
});

describe('ProcessDetailPage run actions', () => {
  beforeEach(() => {
    useProcessMock.mockReturnValue({ data: runningProcess });
    useProcessesMock.mockReturnValue({ data: { processes: [], total: 0, offset: 0, limit: 20 } });
    flowUseProcessesMock.mockReturnValue({ data: undefined });
    openAt('/processes/7');
  });

  it('kills the run through the confirmation dialog and closes it', async () => {
    mutations.kill.mutateAsync.mockResolvedValue(undefined);
    const user = userEvent.setup();
    render(<ProcessDetailPage params={fulfilledParams('7')} />);

    await user.click(screen.getByRole('button', { name: 'Kill process 7' }));
    expect(screen.getByText('Confirm Kill Process')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Kill Process' }));

    expect(mutations.kill.mutateAsync).toHaveBeenCalledWith(7);
    await waitFor(() => expect(screen.queryByText('Confirm Kill Process')).not.toBeInTheDocument());
  });

  it('kills nothing when the confirmation is cancelled', async () => {
    const user = userEvent.setup();
    render(<ProcessDetailPage params={fulfilledParams('7')} />);

    await user.click(screen.getByRole('button', { name: 'Kill process 7' }));
    await user.click(screen.getByRole('button', { name: 'Cancel' }));

    await waitFor(() => expect(screen.queryByText('Confirm Kill Process')).not.toBeInTheDocument());
    expect(mutations.kill.mutateAsync).not.toHaveBeenCalled();
  });

  it('opens the run a retry starts', async () => {
    useProcessMock.mockReturnValue({ data: { ...runningProcess, status: 'FAILED' } });
    mutations.retry.mutateAsync.mockResolvedValue({ processId: 8 });
    const user = userEvent.setup();
    render(<ProcessDetailPage params={fulfilledParams('7')} />);

    await user.click(screen.getByRole('button', { name: 'Retry process 7' }));

    await waitFor(() => expect(router.push).toHaveBeenCalledWith('/processes/8'));
    expect(mutations.retry.mutateAsync).toHaveBeenCalledWith(7);
  });

  it('opens the run a resume starts', async () => {
    useProcessMock.mockReturnValue({ data: { ...runningProcess, status: 'FAILED' } });
    langGraphMock.mockReturnValue({ data: { label: 'lg-run' } });
    mutations.resume.mutateAsync.mockResolvedValue({ processId: 9 });
    const user = userEvent.setup();
    render(<ProcessDetailPage params={fulfilledParams('7')} />);

    await user.click(screen.getByRole('button', { name: 'Resume process 7' }));

    await waitFor(() => expect(router.push).toHaveBeenCalledWith('/processes/9'));
    expect(mutations.resume.mutateAsync).toHaveBeenCalledWith(7);
  });
});

describe('ProcessDetailPage artifact download', () => {
  beforeEach(() => {
    useProcessMock.mockReturnValue({ data: runningProcess });
    useProcessesMock.mockReturnValue({ data: { processes: [], total: 0, offset: 0, limit: 20 } });
    flowUseProcessesMock.mockReturnValue({ data: undefined });
    downloadMock.mockReset();
  });

  it('downloads the picked artifact through its API path', async () => {
    downloadMock.mockResolvedValue(undefined);
    render(<ProcessDetailPage params={fulfilledParams('7')} />);
    await act(async () => {
      pickerSelect.current?.('out/report.txt');
    });
    expect(downloadMock).toHaveBeenCalledWith({
      processId: 7,
      artifactPath: toArtifactApiPath('out/report.txt'),
    });
  });

  it('ignores an empty pick and logs a failed download', async () => {
    const error = vi.spyOn(console, 'error').mockImplementation(() => {});
    downloadMock.mockRejectedValue(new Error('boom'));
    render(<ProcessDetailPage params={fulfilledParams('7')} />);
    await act(async () => {
      pickerSelect.current?.(null);
    });
    expect(downloadMock).not.toHaveBeenCalled();
    await act(async () => {
      pickerSelect.current?.('cmd_0.out');
    });
    expect(error).toHaveBeenCalledWith('Download failed:', expect.any(Error));
    error.mockRestore();
  });
});

describe('ProcessDetailPage workflow panel routing', () => {
  // Two finished executions: the second is the one the LangGraph view tracks.
  const finishedProcess: ProcessInfo = {
    ...runningProcess,
    status: 'FINISHED',
    currentCommand: null,
    currentCommandStart: null,
    executions: runningProcess.executions.map((execution, index) => ({
      ...execution,
      label: index === 0 ? 'first-cmd' : 'lg-run',
    })),
  };

  const expandRow = (label: string) => {
    fireEvent.click(screen.getByText(label).closest('[role="button"]')!);
  };

  beforeEach(() => {
    useProcessMock.mockReturnValue({ data: finishedProcess });
    useProcessesMock.mockReturnValue({ data: { processes: [], total: 0, offset: 0, limit: 20 } });
    flowUseProcessesMock.mockReturnValue({ data: undefined });
  });

  it('shows the tracked workflow status only in the tracked row', () => {
    // The probe (`graph: false`) carries the label; the status (`graph: true`) a
    // loaded graph with no nodes, so the panel renders the thread line only.
    langGraphMock.mockImplementation((_id: number, opts: { graph?: boolean } | undefined) =>
      opts?.graph
        ? { data: { label: 'lg-run', module: 'demo', threadId: 't-1', topology: null, nodes: {}, errors: {}, subs: {} } }
        : { data: { label: 'lg-run' } },
    );
    render(<ProcessDetailPage params={fulfilledParams('7')} />);

    expandRow('first-cmd');
    expect(screen.queryByText('Workflow:')).not.toBeInTheDocument();
    expandRow('lg-run');
    expect(screen.getAllByText('Workflow:')).toHaveLength(1);
    expect(screen.getByText('thread t-1')).toBeInTheDocument();
  });

  it('shows the loading handoff in the tracked row while the first status fetch runs', () => {
    langGraphMock.mockImplementation((_id: number, opts: { graph?: boolean } | undefined) =>
      opts?.graph ? { data: undefined, isFetching: true } : { data: { label: 'lg-run' } },
    );
    render(<ProcessDetailPage params={fulfilledParams('7')} />);

    expandRow('lg-run');
    expect(screen.getByText('Loading workflow status…')).toBeInTheDocument();
  });

  it('shows the live command workflow toggle only when the running command is the LangGraph one', () => {
    useProcessMock.mockReturnValue({ data: runningProcess });
    // The live command's own label: the toggle appears.
    langGraphMock.mockImplementation((_id: number, opts: { graph?: boolean } | undefined) =>
      opts?.graph ? { data: null } : { data: { label: 'third-cmd' } },
    );
    const { unmount } = render(<ProcessDetailPage params={fulfilledParams('7')} />);
    expect(screen.getByRole('button', { name: 'Show workflow' })).toBeInTheDocument();
    unmount();

    // A live command the LangGraph view does not track: no toggle at all.
    langGraphMock.mockReturnValue({ data: null });
    render(<ProcessDetailPage params={fulfilledParams('7')} />);
    expect(screen.queryByRole('button', { name: 'Show workflow' })).not.toBeInTheDocument();
  });
});

describe('ProcessDetailPage before the process loads', () => {
  beforeEach(() => {
    useProcessesMock.mockReturnValue({ data: { processes: [], total: 0, offset: 0, limit: 20 } });
    flowUseProcessesMock.mockReturnValue({ data: undefined });
  });

  it('shows the loading line while the query is pending', () => {
    useProcessMock.mockReturnValue({ data: undefined, error: null });
    render(<ProcessDetailPage params={fulfilledParams('7')} />);
    expect(screen.getByText('Loading process details...')).toBeInTheDocument();
    expect(screen.queryByRole('alert')).not.toBeInTheDocument();
  });

  it.each([
    ['an auth rejection', new HomerApiError('x', { status: 401, statusText: 'Unauthorized' }), /The API rejected the request — sign in/],
    ['an unreachable or CORS-blocked API', Object.assign(new HomerApiError('Failed to fetch'), { failure: 'unreachable' as const }), /Cannot reach the Homer API at .* corsAllowedOrigins/],
    ['a missing process', new HomerApiError('x', { status: 404, statusText: 'Not Found' }), /Process 7 does not exist, or you cannot see it\./],
    ['a server error', new HomerApiError('x', { status: 500, statusText: 'Internal Server Error' }), /HTTP 500 Internal Server Error/],
  ])('shows why instead of loading forever on %s', (_case, error, message) => {
    useProcessMock.mockReturnValue({ data: undefined, error });
    render(<ProcessDetailPage params={fulfilledParams('7')} />);
    expect(screen.getByRole('alert')).toHaveTextContent(message);
    expect(screen.queryByText('Loading process details...')).not.toBeInTheDocument();
  });

  it('keeps showing a loaded process when a later refetch fails', () => {
    useProcessMock.mockReturnValue({ data: runningProcess, error: new HomerApiError('Failed to fetch') });
    render(<ProcessDetailPage params={fulfilledParams('7')} />);
    expect(screen.getByText('first-cmd')).toBeInTheDocument();
    expect(screen.queryByText(/Cannot reach the Homer API/)).not.toBeInTheDocument();
  });
});

describe('ProcessDetailPage with an unusable route id', () => {
  beforeEach(() => {
    useProcessMock.mockReset();
    useProcessMock.mockReturnValue({ data: undefined, error: null });
    useProcessesMock.mockReturnValue({ data: { processes: [], total: 0, offset: 0, limit: 20 } });
    flowUseProcessesMock.mockReturnValue({ data: undefined });
  });

  it.each(['abc', '0', '-1', '1.5', '1e3', ' 7', '9007199254740993', '01', '+7', '007'])(
    'renders not found for %s without asking the API for it',
    (id) => {
      render(<ProcessDetailPage params={fulfilledParams(id)} />);

      const alert = screen.getByRole('alert');
      expect(alert).toHaveTextContent('Process not found');
      expect(alert.textContent).not.toContain(id);
      expect(screen.queryByText('Loading process details...')).not.toBeInTheDocument();

      expect(useProcessMock).toHaveBeenCalledWith(0, false);
      expect(useProcessMock.mock.calls.every(([, enabled]) => enabled === false)).toBe(true);
      expect(useProcessesMock).toHaveBeenCalledWith(expect.objectContaining({ parentProcessId: 0 }), false);
    },
  );

  it('still loads a valid positive id', () => {
    useProcessMock.mockReturnValue({ data: runningProcess });
    render(<ProcessDetailPage params={fulfilledParams('7')} />);

    expect(useProcessMock).toHaveBeenCalledWith(7, true);
    expect(screen.getByText('first-cmd')).toBeInTheDocument();
    expect(screen.queryByRole('alert')).not.toBeInTheDocument();
  });
});

describe('parseProcessId properties', () => {
  it('returns null or a positive safe integer for every string', async () => {
    await fc.assert(
      fc.property(fc.string(), (raw) => {
        const id = parseProcessId(raw);
        return id === null || (Number.isSafeInteger(id) && id > 0);
      }),
    );
  });

  it('accepts exactly the canonical decimal forms it can echo back', async () => {
    await fc.assert(
      fc.property(fc.stringMatching(/^[-+0]*[0-9]{1,25}e?[0-9]{0,3}$/), (raw) => {
        const id = parseProcessId(raw);
        // Accepted inputs are canonical decimals only: a loosened gate (leading
        // zeros, a `+` sign) must fail here, not silently roundtrip.
        return id === null || (/^[1-9]\d*$/.test(raw) && parseProcessId(String(id)) === id);
      }),
    );
  });
});
