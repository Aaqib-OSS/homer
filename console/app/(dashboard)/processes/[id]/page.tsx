'use client';

import { use } from 'react';
import Link from 'next/link';
import {
  useProcess,
  useProcesses,
  useDownloadArtifact,
} from '@/lib/api/queries';
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card';
import { StatusBadge } from '@/components/processes/status-badge';
import { TagChips } from '@/components/processes/tag-chips';
import { BackButton } from '@/components/layout/back-button';
import { ExternalLink } from 'lucide-react';
import { formatCost } from '@/lib/utils/format';
import { costSourceLabel, costSourceTitle } from '@/lib/utils/cost-source';
import { parseProcessId } from '@/lib/utils/process';
import { useCallback, useMemo, useState } from 'react';
import { toArtifactApiPath } from '@/lib/utils/download';
import { ArtifactPickerDialog } from '@/components/processes/artifact-picker-dialog';
import { RunnerPanel } from '@/components/processes/runner-panel';
import { QuestionPanel } from '@/components/questions/question-panel';
import { RunMessagePanel } from '@/components/messages/run-message-panel';
import { ExecutionItem } from '@/components/processes/execution-item';
import { CurrentCommandBox } from '@/components/processes/current-command-box';
import { FailureReason } from '@/components/processes/failure-reason';
import { ProcessActions } from '@/components/processes/process-actions';
import { FlowSection } from '@/components/processes/flow-section';
import { ActionErrorAlert } from '@/components/processes/action-error-alert';
import { KillProcessDialog } from '@/components/processes/kill-process-dialog';
import { ApiErrorAlert } from '@/components/layout/api-error-alert';
import { StatusTimelineCard } from '@/components/processes/status-timeline-card';
import { ChildRunsCard } from '@/components/processes/child-runs-card';
import { useNow } from '@/lib/hooks/use-now';
import { useRunActions } from '@/lib/hooks/use-run-actions';
import { useProcessLangGraphView } from '@/lib/hooks/use-process-lang-graph-view';
import type { WorkflowPanelState } from '@/components/processes/workflow-status';
import type { ArtifactDownloader } from '@/components/processes/artifact-output-tabs';
import type { ProcessInfo, ProcessListResponse } from '@/types/homer';

// Children listed inline on the run page; the full, paged list lives behind
// `/processes?parent=<id>`. A root shows the whole Flow section instead.
const CHILD_RUNS_SHOWN = 20;

// The agent link, group, cost, parent/root run links, Langfuse trace and tags
// under the page title.
function ProcessMeta({ process }: { process: ProcessInfo }) {
  return (
    <>
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-muted-foreground">
        <Link
          href={`/agents/${encodeURIComponent(process.agentName)}`}
          className="text-sm underline underline-offset-4 hover:text-foreground"
        >
          {process.agentName}
        </Link>
        {process.group && (
          <span className="text-sm">
            group <span className="font-medium text-foreground">{process.group}</span>
          </span>
        )}
        {/* The run's cost, from the cost ledger via the status API, so it survives artifact purge. */}
        {!!process.costUsd && (
          <span className="text-sm">
            cost <span className="font-medium text-foreground">{formatCost(process.costUsd)}</span>{' '}
            <span className="rounded border px-1 text-xs" title={costSourceTitle(process.costSource)}>
              {costSourceLabel(process.costSource)}
            </span>
          </span>
        )}
        {process.parentProcessId != null && (
          <Link
            href={`/processes/${process.parentProcessId}`}
            className="text-sm underline underline-offset-4 hover:text-foreground"
          >
            Parent run #{process.parentProcessId}
          </Link>
        )}
        {/* The first run of the whole flow; null on a root, or where the root is unknown (ADR-0058). */}
        {process.rootProcessId != null && (
          <Link
            href={`/processes/${process.rootProcessId}`}
            className="text-sm underline underline-offset-4 hover:text-foreground"
          >
            Root run #{process.rootProcessId}
          </Link>
        )}
        {process.langfuseTraceUrl && (
          <a
            href={process.langfuseTraceUrl}
            target="_blank"
            rel="noopener noreferrer"
            className="inline-flex items-center gap-1 text-sm underline underline-offset-4 hover:text-foreground"
          >
            Langfuse trace
            <ExternalLink className="h-3 w-3" aria-hidden="true" />
          </a>
        )}
      </div>
      {process.tags && process.tags.length > 0 && (
        <TagChips tags={process.tags} className="mt-2" />
      )}
    </>
  );
}

// The live command's workflow panel; absent unless the running command is the LangGraph one.
// `loading` covers only the first fetch, so a refetch keeps the loaded status on screen.
function liveWorkflow(lg: LangGraphView, onToggle: () => void) {
  if (!lg.liveIsLangGraph) return undefined;
  return {
    status: lg.liveWorkflowOpen ? lg.lgStatus.data ?? null : null,
    loading: lg.liveWorkflowOpen && !lg.lgStatus.data && lg.lgStatus.isFetching,
    expanded: lg.liveWorkflowOpen,
    onToggle,
  };
}

// A flow root lists the whole flow instead of the direct-children card (ADR-0058).
function RelatedRuns({
  process,
  processId,
  runs,
}: {
  process: ProcessInfo;
  processId: number;
  runs: ProcessListResponse | undefined;
}) {
  return process.rootProcessId == null ? (
    <FlowSection processId={processId} rootAgentName={process.agentName} />
  ) : (
    <ChildRunsCard parentProcessId={process.id} runs={runs} />
  );
}

type RunActions = ReturnType<typeof useRunActions>;

function useArtifactDownload(processId: number): ArtifactDownloader {
  const downloadArtifact = useDownloadArtifact();
  // Stable callbacks and a stable object: the 1 s `useNow` tick re-renders this
  // page, and the memoized ExecutionItems skip that render only while their props hold still.
  const downloadArtifactAsync = downloadArtifact.mutateAsync;
  const handleArtifactDownload = useCallback(
    async (artifactPath: string | null) => {
      if (!artifactPath) return;

      try {
        await downloadArtifactAsync({
          processId,
          artifactPath: toArtifactApiPath(artifactPath),
        });
      } catch (error) {
        console.error('Download failed:', error);
      }
    },
    [downloadArtifactAsync, processId],
  );
  const pending = downloadArtifact.isPending;
  return useMemo(() => ({ onDownload: handleArtifactDownload, pending }), [handleArtifactDownload, pending]);
}

// The indexes of the expanded execution items, with a stable toggle.
function useExpandedExecutions() {
  const [expanded, setExpanded] = useState<Set<number>>(new Set());
  const toggle = useCallback((index: number) => {
    setExpanded((prev) => {
      const next = new Set(prev);
      if (next.has(index)) {
        next.delete(index);
      } else {
        next.add(index);
      }
      return next;
    });
  }, []);
  return { expanded, toggle };
}

// Which executions are expanded and whether the live command's workflow panel
// is open, plus the LangGraph view that both drive.
function useExecutionsView(processId: number, process: ProcessInfo | undefined) {
  const expansion = useExpandedExecutions();
  const [liveWorkflowExpanded, setLiveWorkflowExpanded] = useState(false);
  const lg = useProcessLangGraphView({
    processId,
    process,
    anyExpanded: expansion.expanded.size > 0,
    liveWorkflowExpanded,
  });
  return { expansion, lg, toggleLiveWorkflow: () => setLiveWorkflowExpanded((v) => !v) };
}

// Direct children of this run (ADR-0058). Disabled unless the route id is a positive
// number, so an unusable id queries nothing.
function useChildRuns(processId: number) {
  return useProcesses(
    { parentProcessId: processId, order: 'asc', limit: CHILD_RUNS_SHOWN },
    Number.isFinite(processId) && processId > 0,
  );
}

type LangGraphView = ReturnType<typeof useProcessLangGraphView>;

// Every execution whose label the LangGraph view does not track shares this
// constant, so `memo(ExecutionItem)` still skips the page's 1 s tick.
const NO_WORKFLOW: WorkflowPanelState = { status: null, loading: false };

// The execution the LangGraph view tracks: its label, and the panel state (stable
// while the polled status holds still) that only that row receives.
function useTrackedWorkflow(lg: LangGraphView) {
  const { data, isFetching } = lg.lgStatus;
  const state = useMemo<WorkflowPanelState>(
    () => ({ status: data ?? null, loading: !data && isFetching }),
    [data, isFetching],
  );
  return { label: lg.lgLabel ?? null, state };
}

function ProcessHeader({
  process,
  actions,
  canResume,
  onDownloadClick,
}: {
  process: ProcessInfo;
  actions: RunActions;
  canResume: boolean;
  onDownloadClick: () => void;
}) {
  return (
    <div className="flex flex-col gap-3 md:flex-row md:items-center md:justify-between">
      <div>
        <h2 className="text-3xl font-bold tracking-tight">Process {process.id}</h2>
        <ProcessMeta process={process} />
      </div>
      <div className="flex flex-wrap items-center gap-3">
        <StatusBadge status={process.status} />
        <ProcessActions
          process={process}
          onDownloadArtifactClick={onDownloadClick}
          onKillClick={() => actions.requestKill(process.id)}
          retry={{ onClick: () => actions.retry(process.id), pending: actions.retryProcess.isPending }}
          resume={
            canResume
              ? { onClick: () => actions.resume(process.id), pending: actions.resumeProcess.isPending }
              : null
          }
        />
      </div>
    </div>
  );
}

/** Why a refused Retry, Resume or Kill reads as an alert, and the kill confirmation behind it. */
function RunActionAlerts({ actions }: { actions: RunActions }) {
  return (
    <>
      <ActionErrorAlert action="Retry" isError={actions.retryProcess.isError} error={actions.retryProcess.error} />
      <ActionErrorAlert action="Resume" isError={actions.resumeProcess.isError} error={actions.resumeProcess.error} />
      <ActionErrorAlert action="Kill" isError={actions.killProcess.isError} error={actions.killProcess.error} />
      <KillProcessDialog {...actions.killDialogProps} />
    </>
  );
}

interface ExecutionsCardProps {
  process: ProcessInfo;
  processId: number;
  now: number;
  expansion: ReturnType<typeof useExpandedExecutions>;
  download: ArtifactDownloader;
  lg: LangGraphView;
  onToggleLiveWorkflow: () => void;
}

// The finished executions, then the command running now, or an empty state.
function ExecutionsCard({ process, processId, now, expansion, download, lg, onToggleLiveWorkflow }: ExecutionsCardProps) {
  const tracked = useTrackedWorkflow(lg);
  return (
    <Card>
      <CardHeader>
        <CardTitle>Executions</CardTitle>
        <CardDescription>Command execution history</CardDescription>
      </CardHeader>
      <CardContent>
        {process.executions.length === 0 && !process.currentCommand ? (
          <p className="text-sm text-muted-foreground">No executions yet</p>
        ) : (
          <div className="space-y-3">
            {process.executions.map((execution, index) => (
              <ExecutionItem
                key={index}
                execution={execution}
                index={index}
                expanded={expansion.expanded.has(index)}
                onToggle={expansion.toggle}
                processId={processId}
                download={download}
                workflow={execution.label === tracked.label ? tracked.state : NO_WORKFLOW}
              />
            ))}
            {process.currentCommand && (
              <CurrentCommandBox
                process={process}
                processId={processId}
                now={now}
                download={download}
                workflow={liveWorkflow(lg, onToggleLiveWorkflow)}
              />
            )}
          </div>
        )}
      </CardContent>
    </Card>
  );
}

/** What an unusable route id shows: not found, with the raw id never echoed. */
function ProcessNotFound() {
  return (
    <ProcessPlaceholder
      processId={0}
      errorTitle="Process not found"
      error={new Error('The run id in the address is not a valid run number.')}
    />
  );
}

/** What the page shows before the process loads: the loading line, or why it cannot load. */
function ProcessPlaceholder({
  processId,
  error,
  errorTitle,
}: {
  processId: number;
  error: Error | null;
  errorTitle?: string;
}) {
  if (error) {
    return (
      <div className="p-6 space-y-6">
        <BackButton fallbackHref="/processes" label="Processes" />
        <ApiErrorAlert
          title={errorTitle ?? 'Failed to load the process'}
          error={error}
          notFound={`Process ${processId} does not exist, or you cannot see it.`}
        />
      </div>
    );
  }
  return (
    <div className="flex items-center justify-center p-8">
      <div className="text-muted-foreground">Loading process details...</div>
    </div>
  );
}

export default function ProcessDetailPage({
  params,
}: {
  params: Promise<{ id: string }>;
}) {
  const resolvedParams = use(params);
  // Hooks stay unconditional (Rules of Hooks); an unusable id reads as 0 and only gates the queries.
  const processId = parseProcessId(resolvedParams.id) ?? 0;
  const { data: process, error } = useProcess(processId, processId > 0);
  const actions = useRunActions();
  const download = useArtifactDownload(processId);
  const [downloadDialogOpen, setDownloadDialogOpen] = useState(false);
  const { expansion, lg, toggleLiveWorkflow } = useExecutionsView(processId, process);
  const now = useNow();
  const { data: children } = useChildRuns(processId);

  if (processId === 0) return <ProcessNotFound />;
  if (!process) return <ProcessPlaceholder processId={processId} error={error} />;

  return (
    <div className="p-6 space-y-6">
      <BackButton fallbackHref="/processes" label="Processes" />
      <ProcessHeader
        process={process}
        actions={actions}
        canResume={lg.resumeEligible && !!lg.lgProbe.data}
        onDownloadClick={() => setDownloadDialogOpen(true)}
      />

      {/* Why a FAILED run never started, when the server stored a reason for it. */}
      {process.failureReason && <FailureReason reason={process.failureReason} variant="detail" />}

      {process.runner && <RunnerPanel runner={process.runner} />}

      <QuestionPanel processId={processId} />

      <RunMessagePanel process={process} />

      <RunActionAlerts actions={actions} />

      <StatusTimelineCard history={process.history} purgeAt={process.purgeAt} />

      <RelatedRuns process={process} processId={processId} runs={children} />

      <ExecutionsCard
        process={process}
        processId={processId}
        now={now}
        expansion={expansion}
        download={download}
        lg={lg}
        onToggleLiveWorkflow={toggleLiveWorkflow}
      />

      <ArtifactPickerDialog
        processId={process.id}
        open={downloadDialogOpen}
        onOpenChange={setDownloadDialogOpen}
        onSelect={(path) => {
          download.onDownload(path);
        }}
      />
    </div>
  );
}
