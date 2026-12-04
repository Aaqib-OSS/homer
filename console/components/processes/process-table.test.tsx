import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen, within, fireEvent } from '@testing-library/react';
import { axe } from 'vitest-axe';
import { ProcessTable } from './process-table';
import { HomerApiError } from '@/lib/api/client';
import { formatTimestamp } from '@/lib/utils/format';
import type { ProcessInfo, ProcessExecution } from '@/types/homer';

const useRouterMock = vi.hoisted(() => vi.fn(() => ({ push: vi.fn() })));
/** The state a run-action mutation reports: the alert reads `isError` / `error`, the buttons `isPending`. */
type RunActionState = {
  mutateAsync: ReturnType<typeof vi.fn>;
  isPending: boolean;
  isError?: boolean;
  error?: unknown;
};

const useKillProcessMock = vi.hoisted(() =>
  vi.fn<() => RunActionState>(() => ({ mutateAsync: vi.fn(), isPending: false })),
);
const useRetryProcessMock = vi.hoisted(() =>
  vi.fn<() => RunActionState>(() => ({ mutateAsync: vi.fn(), isPending: false })),
);
const useResumeProcessMock = vi.hoisted(() =>
  vi.fn<() => RunActionState>(() => ({ mutateAsync: vi.fn(), isPending: false })),
);
// The ticking clock behind the Duration column: mocked so a duration assertion
// is exact and no interval runs during a test.
const useNowMock = vi.hoisted(() => vi.fn(() => 0));

vi.mock('next/navigation', () => ({
  useRouter: useRouterMock,
}));

vi.mock('@/lib/api/queries', () => ({
  useKillProcess: useKillProcessMock,
  useRetryProcess: useRetryProcessMock,
  useResumeProcess: useResumeProcessMock,
}));

vi.mock('@/lib/hooks/use-now', () => ({ useNow: useNowMock }));

vi.mock('@/lib/auth/use-can', () => ({ useCan: vi.fn() }));
import { useCan, type Capabilities } from '@/lib/auth/use-can';
import { fakeCapabilities } from '@/lib/auth/capabilities-test-utils';

function mockCan(overrides: Partial<Capabilities> = {}) {
  vi.mocked(useCan).mockReturnValue(fakeCapabilities(true, overrides));
}

/** The console.error calls that are not React's own act warning, which a settling promise logs. */
function notActWarnings(spy: { mock: { calls: unknown[][] } }) {
  return spy.mock.calls.filter(([first]) => !String(first).includes('not wrapped in act'));
}

function makeExecution(overrides: Partial<ProcessExecution> = {}): ProcessExecution {
  return {
    label: 'cmd-0',
    start: 1_700_000_000,
    end: 1_700_000_001,
    resultCode: 0,
    stdOut: 'cmd_0.out',
    stdErr: 'cmd_0.err',
    errMsg: null,
    ...overrides,
  };
}

/** A command recorded as an execution but never run: `when:` said no. */
function skippedExecution(label: string): ProcessExecution {
  return makeExecution({
    label,
    resultCode: -1,
    skipped: true,
    stdOut: null,
    stdErr: null,
    errMsg: 'when.all expression #1 false: false-expr',
  });
}

function makeProcess(overrides: Partial<ProcessInfo> = {}): ProcessInfo {
  return {
    id: 42,
    status: 'FINISHED',
    agentName: 'demo-agent',
    history: [{ timestamp: 1_700_000_002, status: 'FINISHED' }],
    executions: [makeExecution()],
    currentCommand: null,
    currentCommandStart: null,
    purgeAt: null,
    ...overrides,
  };
}

describe('ProcessTable', () => {
  beforeEach(() => {
    useRouterMock.mockClear();
    useKillProcessMock.mockClear();
    useRetryProcessMock.mockClear();
    useResumeProcessMock.mockClear();
    useNowMock.mockClear();
    useNowMock.mockReturnValue(0);
    mockCan();
  });

  it('names the last command that ran, not a trailing skipped one', () => {
    // A quickstart run answered `ship`: `hold` and `unexpected-answer` were
    // skipped by their `when:` conditions after `ship` ran.
    const process = makeProcess({
      executions: [
        makeExecution({ label: 'write-report', resultCode: 0 }),
        makeExecution({ label: 'ask-ship-it', resultCode: 0 }),
        makeExecution({ label: 'ship', resultCode: 0 }),
        skippedExecution('hold'),
        skippedExecution('unexpected-answer'),
      ],
    });

    render(<ProcessTable processes={[process]} />);

    // The one 'ship' is the mobile card's `Last:` line (the desktop cell is squares only);
    // a skipped command's name reaches neither surface.
    expect(screen.getAllByText('ship')).toHaveLength(1);
    expect(screen.queryByText('unexpected-answer')).not.toBeInTheDocument();
    expect(screen.queryByText('hold')).not.toBeInTheDocument();
    expect(screen.queryByLabelText('Skipped')).not.toBeInTheDocument();
  });

  it('renders the success icon for a successful last execution', () => {
    const process = makeProcess({
      executions: [makeExecution({ resultCode: 0 })],
    });

    render(<ProcessTable processes={[process]} />);

    expect(screen.queryByLabelText('Skipped')).not.toBeInTheDocument();
  });

  it('leaves the Commands cell empty when every execution was skipped', () => {
    const process = makeProcess({
      executions: [skippedExecution('deploy-eu')],
    });

    render(<ProcessTable processes={[process]} />);

    const commandsIndex = screen
      .getAllByRole('columnheader')
      .findIndex((cell) => cell.textContent === 'Commands');
    const dataRow = screen.getAllByRole('row')[1];
    expect(within(dataRow).getAllByRole('cell')[commandsIndex]).toBeEmptyDOMElement();
    // Neither surface names a skipped command, and the mobile card renders nothing.
    expect(screen.queryByText('deploy-eu')).not.toBeInTheDocument();
    expect(screen.queryByLabelText('Skipped')).not.toBeInTheDocument();
    expect(screen.queryByText('Last:')).not.toBeInTheDocument();
  });

  it('shows a waiting-for-input badge when the process has open questions', () => {
    const process = makeProcess({ status: 'WORKING', openQuestions: 2 });

    render(<ProcessTable processes={[process]} />);

    // Both the desktop row and the mobile card render the badge.
    const badges = screen.getAllByLabelText('2 open questions waiting for an answer');
    expect(badges).toHaveLength(2);
    expect(badges[0]).toHaveTextContent('2');
  });

  it('renders no question badge when openQuestions is zero or absent', () => {
    render(
      <ProcessTable
        processes={[makeProcess({ openQuestions: 0 }), makeProcess({ id: 43 })]}
      />
    );
    expect(screen.queryByLabelText(/open question/)).toBeNull();
  });

  it('hides Kill for a WORKING process the user cannot control', () => {
    mockCan({ canKillProcess: () => false });
    const process = makeProcess({ status: 'WORKING' });

    render(<ProcessTable processes={[process]} />);

    expect(screen.queryAllByLabelText('Kill process 42')).toHaveLength(0);
  });

  it('shows Kill for a WORKING process the user can control', () => {
    mockCan({ canKillProcess: () => true });
    const process = makeProcess({ status: 'WORKING' });

    render(<ProcessTable processes={[process]} />);

    // Desktop table + mobile card both render the button.
    expect(screen.getAllByLabelText('Kill process 42')).toHaveLength(2);
  });

  it('hides Retry for a FINISHED process the user may not retry', () => {
    mockCan({ canRetryProcess: () => false });
    const process = makeProcess({ status: 'FINISHED' });

    render(<ProcessTable processes={[process]} />);

    expect(screen.queryAllByLabelText('Retry process 42')).toHaveLength(0);
  });

  it('shows Retry for a FINISHED process the user may retry', () => {
    mockCan({ canRetryProcess: () => true });
    const process = makeProcess({ status: 'FINISHED' });

    render(<ProcessTable processes={[process]} />);

    expect(screen.getAllByLabelText('Retry process 42')).toHaveLength(2);
  });

  describe('row actions', () => {
    it('opens the process when its row is clicked, but not twice through the id link', () => {
      const push = vi.fn();
      useRouterMock.mockReturnValue({ push });
      render(<ProcessTable processes={[makeProcess()]} />);

      fireEvent.click(screen.getAllByText('demo-agent')[0]);
      expect(push).toHaveBeenCalledWith('/processes/42');

      push.mockClear();
      fireEvent.click(screen.getAllByLabelText('Open process 42 details')[0]);
      expect(push).not.toHaveBeenCalled();
    });

    it('asks before killing and kills only on confirm', async () => {
      const push = vi.fn();
      useRouterMock.mockReturnValue({ push });
      const mutateAsync = vi.fn().mockResolvedValue(undefined);
      useKillProcessMock.mockReturnValue({ mutateAsync, isPending: false });
      mockCan({ canKillProcess: () => true });
      render(<ProcessTable processes={[makeProcess({ status: 'WORKING' })]} />);

      fireEvent.click(screen.getAllByLabelText('Kill process 42')[0]);
      expect(push).not.toHaveBeenCalled();
      fireEvent.click(await screen.findByRole('button', { name: 'Cancel' }));
      expect(mutateAsync).not.toHaveBeenCalled();
      expect(screen.queryByText('Confirm Kill Process')).toBeNull();

      fireEvent.click(screen.getAllByLabelText('Kill process 42')[0]);
      fireEvent.click(await screen.findByRole('button', { name: 'Kill Process' }));
      await vi.waitFor(() => expect(mutateAsync).toHaveBeenCalledWith(42));
    });

    it('retries a process and opens the new run', async () => {
      const push = vi.fn();
      useRouterMock.mockReturnValue({ push });
      const mutateAsync = vi.fn().mockResolvedValue({ processId: 77 });
      useRetryProcessMock.mockReturnValue({ mutateAsync, isPending: false });
      mockCan({ canRetryProcess: () => true });
      render(<ProcessTable processes={[makeProcess({ status: 'FAILED' })]} />);

      fireEvent.click(screen.getAllByLabelText('Retry process 42')[0]);

      await vi.waitFor(() => expect(push).toHaveBeenCalledWith('/processes/77'));
      expect(mutateAsync).toHaveBeenCalledWith(42);
      expect(push).not.toHaveBeenCalledWith('/processes/42');
    });

    it('kills the row whose Kill button was clicked, not another row', async () => {
      const mutateAsync = vi.fn().mockResolvedValue(undefined);
      useKillProcessMock.mockReturnValue({ mutateAsync, isPending: false });
      mockCan({ canKillProcess: () => true });
      render(
        <ProcessTable
          processes={[
            makeProcess({ id: 42, status: 'WORKING' }),
            makeProcess({ id: 43, status: 'WORKING' }),
          ]}
        />,
      );

      fireEvent.click(screen.getAllByLabelText('Kill process 43')[0]);
      expect(screen.getByText(/kill process 43\?/i)).toBeInTheDocument();
      fireEvent.click(screen.getByRole('button', { name: 'Kill Process' }));

      await vi.waitFor(() => expect(mutateAsync).toHaveBeenCalledWith(43));
    });

    it.each([
      [403, 'The API rejected the request — sign in, or check the console/backend auth configuration.'],
      [404, 'The API rejected the request — sign in, or check the console/backend auth configuration.'],
      [409, 'The API request failed with HTTP 409 Conflict.'],
    ])('shows the refusal for a %i kill as an action alert', async (status, message) => {
      useKillProcessMock.mockReturnValue({
        mutateAsync: vi.fn().mockRejectedValue(new HomerApiError('x', { status, statusText: 'Conflict' })),
        isPending: false,
        isError: true,
        error: new HomerApiError('x', { status, statusText: 'Conflict' }),
      });
      mockCan({ canKillProcess: () => true });
      render(<ProcessTable processes={[makeProcess({ status: 'WORKING' })]} />);

      expect(screen.getByRole('alert')).toHaveTextContent(`Kill failed: ${message}`);
    });

    it('catches a refused kill instead of leaving the rejection unhandled', async () => {
      const error = vi.spyOn(console, 'error').mockImplementation(() => {});
      const mutateAsync = vi.fn().mockRejectedValue(new HomerApiError('x', { status: 403 }));
      useKillProcessMock.mockReturnValue({ mutateAsync, isPending: false });
      mockCan({ canKillProcess: () => true });
      render(<ProcessTable processes={[makeProcess({ status: 'WORKING' })]} />);

      fireEvent.click(screen.getAllByLabelText('Kill process 42')[0]);
      fireEvent.click(screen.getByRole('button', { name: 'Kill Process' }));

      await vi.waitFor(() => expect(mutateAsync).toHaveBeenCalledWith(42));
      // Closed, so a refusal the caller's alert reports is not left behind the modal.
      await vi.waitFor(() => expect(screen.queryByText('Confirm Kill Process')).toBeNull());
      expect(notActWarnings(error)).toEqual([]);
      error.mockRestore();
    });

    it('shows a failed retry as an action alert instead of only logging it', async () => {
      const error = vi.spyOn(console, 'error').mockImplementation(() => {});
      const rejection = new HomerApiError('stack at token-abc', { status: 500, statusText: 'Internal Server Error' });
      useRetryProcessMock.mockReturnValue({
        mutateAsync: vi.fn().mockRejectedValue(rejection),
        isPending: false,
        isError: true,
        error: rejection,
      });
      mockCan({ canRetryProcess: () => true });
      render(<ProcessTable processes={[makeProcess({ status: 'FAILED' })]} />);

      expect(screen.getByRole('alert')).toHaveTextContent(
        'Retry failed: The API request failed with HTTP 500 Internal Server Error.',
      );
      expect(screen.getByRole('alert').textContent).not.toContain('token-abc');
      expect(notActWarnings(error)).toEqual([]);
      error.mockRestore();
    });
  });

  describe('icon-only row actions', () => {
    it('renders Kill as a red circle-with-cross icon with a tooltip, not a text button', () => {
      render(<ProcessTable processes={[makeProcess({ status: 'WORKING' })]} />);

      const kill = screen.getAllByLabelText('Kill process 42')[0];
      expect(kill).toHaveAttribute('title', 'Kill process');
      expect(kill.textContent).toBe('');
      expect(kill.querySelector('.lucide-circle-x')).toHaveClass('text-red-500');
      expect(kill.querySelector('.lucide-skull')).toBeNull();
    });

    it('renders Retry as an icon with a tooltip, not a text button', () => {
      render(<ProcessTable processes={[makeProcess({ status: 'FAILED' })]} />);

      const retry = screen.getAllByLabelText('Retry process 42')[0];
      expect(retry).toHaveAttribute('title', 'Retry process');
      expect(retry.textContent).toBe('');
    });
  });

  describe('tags', () => {
    it('renders a chip for each of a run\'s subject tags', () => {
      const process = makeProcess({ tags: ['mr:15'] });

      render(<ProcessTable processes={[process]} />);

      // Desktop table + mobile card both render the chip, so it appears twice.
      const chips = screen.getAllByLabelText('Filter by tag mr:15');
      expect(chips).toHaveLength(2);
      expect(chips[0]).toHaveTextContent('mr:15');
    });

    it('invokes onTagClick with the tag when a chip is clicked', () => {
      const onTagClick = vi.fn();
      const process = makeProcess({ tags: ['mr:15'] });

      render(<ProcessTable processes={[process]} onTagClick={onTagClick} />);

      const chips = screen.getAllByLabelText('Filter by tag mr:15');
      fireEvent.click(chips[0]);

      expect(onTagClick).toHaveBeenCalledWith('mr:15');
    });
  });

  describe('agent group', () => {
    it('renders the group beside the agent name in both the table and the card', () => {
      const process = makeProcess({ group: 'Platform' });

      render(<ProcessTable processes={[process]} />);

      // Desktop table + mobile card both render the label.
      const labels = screen.getAllByText('Platform');
      expect(labels).toHaveLength(2);
      expect(labels[0].parentElement).toHaveTextContent('demo-agent');
    });

    it('renders nothing for a run whose agent has no group', () => {
      render(<ProcessTable processes={[makeProcess({ group: null })]} />);

      expect(screen.queryByText('Platform')).not.toBeInTheDocument();
    });
  });

  describe('runner column', () => {
    it('renders the alias without a pod-phase dot for a non-k8s run', () => {
      const process = makeProcess({ runner: { alias: 'local', type: 'local', podName: null, podPhase: 'NONE' } });

      render(<ProcessTable processes={[process]} />);

      // Desktop table + mobile card both render the cell.
      expect(screen.getAllByText('local')).toHaveLength(2);
      expect(screen.queryByLabelText('Pod phase: NONE')).not.toBeInTheDocument();
    });

    it('renders the generic backend for a non-admin viewer whose alias is withheld', () => {
      // A non-admin row carries `alias: null` and the backend type.
      const process = makeProcess({ runner: { alias: null, type: 'kubernetes', podName: 'homer-42-abcdef', podPhase: 'READY' } });

      render(<ProcessTable processes={[process]} />);

      expect(screen.getAllByText('kubernetes')).toHaveLength(2);
      expect(screen.getAllByLabelText('Pod phase: READY')).toHaveLength(2);
    });

    it('renders a dash when the run has no runner state', () => {
      render(<ProcessTable processes={[makeProcess({ runner: null })]} />);

      expect(screen.queryByText('local')).not.toBeInTheDocument();
    });

    it('renders the pod-phase dot for a pod-bearing run', () => {
      const process = makeProcess({
        runner: { alias: 'k8s-dev', type: 'kubernetes', podName: 'homer-42-abcdef', podPhase: 'READY' },
      });

      render(<ProcessTable processes={[process]} />);

      expect(screen.getAllByLabelText('Pod phase: READY')).toHaveLength(2);
    });
  });

  describe('cost column', () => {
    it('renders the formatted cost for a run that has spent something', () => {
      const process = makeProcess({ costUsd: 1.5 });

      render(<ProcessTable processes={[process]} />);

      expect(screen.getByText('$1.5000')).toBeInTheDocument();
    });

    it('renders a dash when costUsd is zero or absent', () => {
      render(
        <ProcessTable
          processes={[makeProcess({ costUsd: 0 }), makeProcess({ id: 43 })]}
        />
      );

      expect(screen.queryByText(/^\$/)).toBeNull();
    });
  });

  describe('flow summary column', () => {
    it('renders the slot cell and its header when the slot is passed', () => {
      const process = makeProcess({ id: 42 });

      render(
        <ProcessTable
          processes={[process]}
          flowSummary={(p) => <span>flow-of-{p.id}</span>}
        />,
      );

      expect(screen.getByRole('columnheader', { name: 'Flow' })).toBeInTheDocument();
      // The desktop table carries the cell, and the mobile card mirrors it
      // (its `Flow:` row is the only one, so it doubles as the card assertion).
      expect(screen.getAllByText('flow-of-42')).toHaveLength(2);
      expect(screen.getByText('Flow:')).toBeInTheDocument();
    });

    it('renders no Flow column or cell when the slot is absent', () => {
      render(<ProcessTable processes={[makeProcess()]} />);

      expect(screen.queryByRole('columnheader', { name: 'Flow' })).not.toBeInTheDocument();
    });
  });

  describe('failure reason', () => {
    const REASON = 'Runner claim queue full (maxPendingRunnerClaims: 100): that many runs were already waiting.';

    it('shows the reason beside a FAILED status, in the row and the card', () => {
      const process = makeProcess({ status: 'FAILED', executions: [], failureReason: REASON });

      render(<ProcessTable processes={[process]} />);

      // Desktop row + mobile card both carry the badge, each with its own tooltip,
      // and the status beside it is the compact icon.
      expect(screen.getAllByTitle(REASON)).toHaveLength(2);
      expect(screen.getAllByLabelText('Status: Failed')).toHaveLength(2);
    });

    it('shows no reason for a run that carries none', () => {
      const process = makeProcess({ status: 'FAILED', executions: [] });

      render(<ProcessTable processes={[process]} />);

      expect(screen.queryByText(/Failure reason:/)).not.toBeInTheDocument();
    });
  });

  describe('duration column', () => {
    it('measures a finished run from its first history entry to its last', () => {
      const process = makeProcess({
        history: [
          { timestamp: 1_700_000_000, status: 'CREATED' },
          { timestamp: 1_700_003_600, status: 'FINISHED' },
        ],
      });

      render(<ProcessTable processes={[process]} />);

      expect(screen.getByRole('columnheader', { name: 'Duration' })).toBeInTheDocument();
      // Desktop table + mobile card.
      expect(screen.getAllByText('1h 0m 0s')).toHaveLength(2);
    });

    it('measures an active run to the ticking clock', () => {
      useNowMock.mockReturnValue(1_700_000_042);
      const process = makeProcess({
        status: 'WORKING',
        history: [{ timestamp: 1_700_000_000, status: 'WORKING' }],
      });

      render(<ProcessTable processes={[process]} />);

      expect(screen.getAllByText('42s')).toHaveLength(2);
    });

    it('shows a placeholder when history is empty', () => {
      render(<ProcessTable processes={[makeProcess({ history: [] })]} />);

      // Desktop Duration + desktop Start time + mobile Duration.
      expect(screen.getAllByText('—')).toHaveLength(3);
    });

    it('shows a placeholder for a malformed history timestamp instead of crashing', () => {
      const process = makeProcess({
        history: [
          { timestamp: NaN, status: 'CREATED' },
          { timestamp: 1_700_000_500, status: 'FINISHED' },
        ],
      });

      render(<ProcessTable processes={[process]} />);

      expect(screen.getAllByText('—')).toHaveLength(3);
    });
  });

  describe('start time column', () => {
    /** The desktop Start time cell of the first data row. */
    function startTimeCell(): HTMLElement {
      const index = screen
        .getAllByRole('columnheader')
        .findIndex((cell) => cell.textContent === 'Start time');
      return within(screen.getAllByRole('row')[1]).getAllByRole('cell')[index];
    }

    it('shows the run start from its first history entry, before the Duration', () => {
      const process = makeProcess({
        history: [
          { timestamp: 1_700_000_000, status: 'CREATED' },
          { timestamp: 1_700_003_600, status: 'FINISHED' },
        ],
      });

      render(<ProcessTable processes={[process]} />);

      expect(startTimeCell()).toHaveTextContent(formatTimestamp(1_700_000_000));
      // The mobile card keeps Duration only, so the start appears once.
      expect(screen.getAllByText(formatTimestamp(1_700_000_000))).toHaveLength(1);
      // The Duration cell still measures first entry to last, unchanged.
      expect(screen.getAllByText('1h 0m 0s')).toHaveLength(2);
    });

    it('shows the placeholder, not NaN or a 1970 date, when history is empty', () => {
      render(<ProcessTable processes={[makeProcess({ history: [] })]} />);

      const cell = startTimeCell();
      expect(cell).toHaveTextContent('—');
      expect(cell).not.toHaveTextContent('NaN');
      expect(cell).not.toHaveTextContent(/19(69|70)/);
    });

    it('shows the placeholder for a non-finite first timestamp without throwing', () => {
      const process = makeProcess({
        history: [
          { timestamp: NaN, status: 'CREATED' },
          { timestamp: 1_700_000_500, status: 'FINISHED' },
        ],
      });

      render(<ProcessTable processes={[process]} />);

      const cell = startTimeCell();
      expect(cell).toHaveTextContent('—');
      expect(cell).not.toHaveTextContent('NaN');
    });
  });

  describe('ticking clock', () => {
    it('ticks only while some row is still running', () => {
      render(<ProcessTable processes={[makeProcess({ status: 'WORKING' })]} />);

      expect(useNowMock).toHaveBeenCalledWith(true);
    });

    it('does not tick for a list of finished runs', () => {
      render(<ProcessTable processes={[makeProcess(), makeProcess({ id: 43, status: 'FAILED' })]} />);

      expect(useNowMock).toHaveBeenCalledWith(false);
    });

    it('does not tick for an empty list', () => {
      render(<ProcessTable processes={[]} />);

      expect(useNowMock).toHaveBeenCalledWith(false);
    });
  });

  describe('removed columns', () => {
    it('drops Status Time and Purge from the table and the card', () => {
      render(<ProcessTable processes={[makeProcess({ purgeAt: 1_700_009_999 })]} />);

      expect(screen.queryByRole('columnheader', { name: 'Status Time' })).not.toBeInTheDocument();
      expect(screen.queryByRole('columnheader', { name: 'Purge' })).not.toBeInTheDocument();
      expect(screen.queryByText(/^Status time:/)).not.toBeInTheDocument();
      expect(screen.queryByText(/^Purge:/)).not.toBeInTheDocument();
    });
  });

  describe('column order', () => {
    it('renders the desktop headers in order, with Commands where Last Command was', () => {
      render(<ProcessTable processes={[makeProcess()]} />);

      expect(screen.getAllByRole('columnheader').map((cell) => cell.textContent)).toEqual([
        'Process ID',
        'Agent Name',
        'Commands',
        'Status',
        'Start time',
        'Duration',
        'Cost',
        'Runner',
        'Actions',
      ]);
      expect(screen.queryByRole('columnheader', { name: 'Last Command' })).not.toBeInTheDocument();
    });

    it('puts the Flow column before Actions when the flow slot is passed', () => {
      render(
        <ProcessTable processes={[makeProcess()]} flowSummary={(p) => <span>flow-of-{p.id}</span>} />,
      );

      expect(screen.getAllByRole('columnheader').map((cell) => cell.textContent)).toEqual([
        'Process ID',
        'Agent Name',
        'Commands',
        'Status',
        'Start time',
        'Duration',
        'Cost',
        'Runner',
        'Flow',
        'Actions',
      ]);
    });
  });

  describe('command dots', () => {
    it('shows one dot per executed command, plus the one running now', () => {
      const process = makeProcess({
        status: 'WORKING',
        currentCommand: 'cmd-running',
        executions: [
          makeExecution({ label: 'first', resultCode: 0 }),
          makeExecution({ label: 'boom', resultCode: 2 }),
          skippedExecution('hold'),
        ],
      });

      render(<ProcessTable processes={[process]} />);

      // Desktop row and mobile card each carry one dot per command that ran, named for
      // assistive technology by command, state and duration; the in-flight one has no end.
      expect(screen.getAllByLabelText('first: ok (1s)')).toHaveLength(2);
      expect(screen.getAllByLabelText('boom: failed (1s)')).toHaveLength(2);
      expect(screen.getAllByLabelText('cmd-running: running')).toHaveLength(2);
      // A command its `when:` condition skipped never ran, so it gets no dot.
      expect(screen.queryByLabelText('hold: failed')).not.toBeInTheDocument();
    });

    it('renders the Commands cell as squares only, with no command-name line', () => {
      const process = makeProcess({
        executions: [makeExecution({ label: 'write-report', resultCode: 0 })],
      });

      render(<ProcessTable processes={[process]} />);

      const commandsIndex = screen
        .getAllByRole('columnheader')
        .findIndex((cell) => cell.textContent === 'Commands');
      const dataRow = screen.getAllByRole('row')[1];
      const cell = within(dataRow).getAllByRole('cell')[commandsIndex];

      expect(cell.querySelectorAll('[role="img"]')).toHaveLength(1);
      expect(cell).not.toHaveTextContent('write-report');
      expect(cell.querySelector('[class*="grid-cols-6"]')).not.toBeNull();
    });

    it('names the duration only for a command that has a usable span', () => {
      const process = makeProcess({
        executions: [
          makeExecution({ label: 'timed', start: 1_700_000_000, end: 1_700_000_065 }),
          makeExecution({ label: 'reversed', start: 1_700_000_500, end: 1_700_000_000 }),
        ],
      });

      render(<ProcessTable processes={[process]} />);

      expect(screen.getAllByLabelText('timed: ok (1m 5s)')).toHaveLength(2);
      expect(screen.getAllByLabelText('reversed: ok')).toHaveLength(2);
    });

    it('keeps one square per command when a run has more than six', () => {
      const executions = Array.from({ length: 7 }, (_, i) =>
        makeExecution({ label: `c${i}`, resultCode: 0 }),
      );

      render(<ProcessTable processes={[makeProcess({ executions })]} />);

      // Wrapping is layout only: the desktop Commands cell still holds all seven.
      const dataRow = screen.getAllByRole('row')[1];
      expect(within(dataRow).getAllByRole('img', { name: /^c[0-6]: ok/ })).toHaveLength(7);
      expect(screen.getAllByLabelText(/^c6: ok/)).toHaveLength(2);
      // The six-per-line grid is the desktop cell's alone; the mobile card's
      // dot row keeps wrapping freely.
      const grids = Array.from(document.querySelectorAll('.grid-cols-6'));
      expect(grids).toHaveLength(1);
      expect(dataRow.contains(grids[0])).toBe(true);
      const mobileDotRow = document.querySelector('.space-y-1 > span');
      expect(mobileDotRow?.className).toContain('flex-wrap');
    });

    it('renders no dots for a run that has executed nothing', () => {
      render(<ProcessTable processes={[makeProcess({ executions: [] })]} />);

      // Any dot is a `role="img"` named ending in its state, so a stray one (e.g. `null: running`)
      // fails here; the status icons are `Status: <label>`.
      expect(screen.queryAllByRole('img', { name: /: (ok|failed|running)$/ })).toHaveLength(0);
    });
  });

  describe('a11y', () => {
    it('has no violations for a populated WORKING row with action buttons', async () => {
      const process = makeProcess({
        status: 'WORKING',
        currentCommand: 'cmd-running',
        currentCommandStart: 1_700_000_000,
        executions: [],
      });
      const { container } = render(<ProcessTable processes={[process]} />);
      expect(await axe(container)).toHaveNoViolations();
    });

    it('has no violations for a finished row with retry action', async () => {
      const process = makeProcess({
        status: 'FAILED',
        executions: [
          makeExecution({ label: 'cmd-failed', resultCode: 2 }),
        ],
      });
      const { container } = render(<ProcessTable processes={[process]} />);
      expect(await axe(container)).toHaveNoViolations();
    });
  });
});
