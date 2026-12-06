import { describe, it, expect, vi } from 'vitest';
import { render, screen, fireEvent } from '@testing-library/react';
import { axe } from 'vitest-axe';
import { CurrentCommandBox } from './current-command-box';
import type { LangGraphRunStatus, ProcessExecution, ProcessInfo } from '@/types/homer';

vi.mock('./workflow-status', () => ({
  WorkflowStatus: () => <div data-testid="workflow-status" />,
}));

const tabsRenders = vi.hoisted(() => ({ count: 0 }));

// The real tabs are memoized; the stand-in is too, so a rerender that leaves its
// props holding still is observable here.
vi.mock('./artifact-output-tabs', async () => {
  const { memo: memoize } = await import('react');
  return {
    ArtifactOutputTabs: memoize(function ArtifactOutputTabs(props: Record<string, unknown>) {
      tabsRenders.count++;
      return <div data-testid="artifact-output-tabs" data-props={JSON.stringify(props)} />;
    }),
  };
});

function makeWorkflow(): LangGraphRunStatus {
  return {
    label: 'flow',
    module: 'm:graph',
    threadId: 't1',
    topology: { nodes: [{ id: 'a' }], edges: [] },
    nodes: { a: 'done' },
    errors: null,
  };
}

function executions(count: number): ProcessExecution[] {
  return Array.from({ length: count }, (_, i) => ({
    label: `cmd-${i}`,
    start: 1_700_000_000 + i,
    end: 1_700_000_001 + i,
    resultCode: 0,
    stdOut: null,
    stdErr: null,
    errMsg: null,
  }));
}

function makeProcess(overrides: Partial<ProcessInfo> = {}): ProcessInfo {
  return {
    id: 42,
    status: 'WORKING',
    agentName: 'demo',
    history: [],
    executions: executions(2),
    currentCommand: 'deploy-eu',
    currentCommandStart: 1_700_000_000,
    purgeAt: null,
    ...overrides,
  };
}

function renderBox(overrides: Partial<React.ComponentProps<typeof CurrentCommandBox>> = {}) {
  const onDownload = vi.fn();
  const result = render(
    <CurrentCommandBox
      process={makeProcess()}
      processId={42}
      now={1_700_000_010}
      download={{ onDownload, pending: false }}
      {...overrides}
    />
  );
  return { ...result, onDownload };
}

function shownProps(): Record<string, unknown> {
  const tabs = screen.getByTestId('artifact-output-tabs');
  return JSON.parse(tabs.getAttribute('data-props') ?? '{}');
}

describe('CurrentCommandBox', () => {
  it('renders the command name and running indicator', () => {
    renderBox();
    expect(screen.getByText('deploy-eu')).toBeInTheDocument();
    expect(screen.getByText('Running...')).toBeInTheDocument();
  });

  it('is collapsed by default and does not render the output tabs', () => {
    renderBox();
    expect(screen.queryByTestId('artifact-output-tabs')).not.toBeInTheDocument();
    expect(screen.getByLabelText('Show output')).toBeInTheDocument();
  });

  it('toggles the output tabs open and closed, passing cmd_N paths for the next execution', () => {
    renderBox({ process: makeProcess({ executions: executions(3) }) });

    fireEvent.click(screen.getByLabelText('Show output'));
    expect(shownProps()).toMatchObject({
      artifacts: {
        processId: 42,
        stdoutPath: 'cmd_3.out',
        stderrPath: 'cmd_3.err',
        executionIndex: 3,
      },
      download: { pending: false },
      enabled: true,
      commandStart: 1_700_000_000,
    });
    expect(screen.getByLabelText('Hide output')).toBeInTheDocument();

    fireEvent.click(screen.getByLabelText('Hide output'));
    expect(screen.queryByTestId('artifact-output-tabs')).not.toBeInTheDocument();
  });

  it('uses currentCommandIndex (falling back to the execution count when null) for the cmd_N paths, and passes the command kind', () => {
    renderBox({
      process: makeProcess({ executions: executions(3), currentCommandIndex: 5, currentCommandKind: 'codex' }),
    });

    fireEvent.click(screen.getByLabelText('Show output'));
    expect(shownProps()).toMatchObject({
      artifacts: { stdoutPath: 'cmd_5.out', stderrPath: 'cmd_5.err', executionIndex: 5 },
      kind: 'codex',
    });
  });

  it('falls back to the execution count when currentCommandIndex is null', () => {
    renderBox({ process: makeProcess({ executions: executions(3), currentCommandIndex: null }) });

    fireEvent.click(screen.getByLabelText('Show output'));
    expect(shownProps()).toMatchObject({
      artifacts: { stdoutPath: 'cmd_3.out', executionIndex: 3 },
    });
  });

  it('omits timing block when commandStart is null', () => {
    const { container } = renderBox({ process: makeProcess({ currentCommandStart: null, executions: [] }) });
    // the right-hand timing div should have no children
    const timing = container.querySelector('.text-right');
    expect(timing?.children.length).toBe(0);
  });

  it('hides the workflow toggle when no workflow panel is given', () => {
    renderBox();
    expect(screen.queryByLabelText(/show workflow/i)).not.toBeInTheDocument();
  });

  it('fires onToggle and flips the toggle label when expanded', () => {
    const onToggle = vi.fn();
    const { rerender } = renderBox({
      workflow: { status: null, loading: false, expanded: false, onToggle },
    });
    fireEvent.click(screen.getByLabelText('Show workflow'));
    expect(onToggle).toHaveBeenCalledTimes(1);

    rerender(
      <CurrentCommandBox
        process={makeProcess()}
        processId={42}
        now={1_700_000_010}
        download={{ onDownload: vi.fn(), pending: false }}
        workflow={{ status: null, loading: false, expanded: true, onToggle }}
      />
    );
    expect(screen.getByLabelText('Hide workflow')).toBeInTheDocument();
  });

  it('renders the workflow when expanded, a loading hint while fetching, and nothing when collapsed', () => {
    const { rerender } = renderBox({
      workflow: { status: null, loading: true, expanded: true, onToggle: vi.fn() },
    });
    expect(screen.getByText(/loading workflow status/i)).toBeInTheDocument();

    rerender(
      <CurrentCommandBox
        process={makeProcess()}
        processId={42}
        now={1_700_000_010}
        download={{ onDownload: vi.fn(), pending: false }}
        workflow={{ status: makeWorkflow(), loading: false, expanded: true, onToggle: vi.fn() }}
      />
    );
    expect(screen.getByTestId('workflow-status')).toBeInTheDocument();

    rerender(
      <CurrentCommandBox
        process={makeProcess()}
        processId={42}
        now={1_700_000_010}
        download={{ onDownload: vi.fn(), pending: false }}
        workflow={{ status: makeWorkflow(), loading: false, expanded: false, onToggle: vi.fn() }}
      />
    );
    expect(screen.queryByTestId('workflow-status')).not.toBeInTheDocument();
    expect(screen.queryByText(/loading workflow status/i)).not.toBeInTheDocument();
  });

  it('does not re-render the output tabs when only `now` changes', () => {
    // The page's 1 s timer re-renders the box; the memoized tabs must not redraw.
    const process = makeProcess();
    const download = { onDownload: vi.fn(), pending: false };
    tabsRenders.count = 0;
    const { rerender } = render(
      <CurrentCommandBox process={process} processId={42} now={1_700_000_010} download={download} />
    );
    fireEvent.click(screen.getByLabelText('Show output'));
    const afterOpen = tabsRenders.count;
    expect(afterOpen).toBeGreaterThan(0);

    rerender(
      <CurrentCommandBox process={process} processId={42} now={1_700_000_011} download={download} />
    );
    expect(tabsRenders.count).toBe(afterOpen);
  });

  describe('a11y', () => {
    it('has no violations for a running command', async () => {
      const { container } = renderBox({ process: makeProcess({ executions: executions(1) }) });
      expect(await axe(container)).toHaveNoViolations();
    });

    it('has no violations with the output tabs expanded', async () => {
      const { container } = renderBox({ process: makeProcess({ executions: executions(1) }) });
      fireEvent.click(screen.getByLabelText('Show output'));
      expect(await axe(container)).toHaveNoViolations();
    });
  });
});
