'use client';

import { useMemo, useState } from 'react';
import { Button } from '@/components/ui/button';
import { Eye, Loader2, type LucideIcon, Workflow } from 'lucide-react';
import { formatTimestamp, formatDuration } from '@/lib/utils/format';
import { WorkflowStatus, type WorkflowPanelState } from '@/components/processes/workflow-status';
import { ArtifactOutputTabs, type ArtifactDownloader, type CommandArtifacts } from '@/components/processes/artifact-output-tabs';
import type { ProcessInfo } from '@/types/homer';

interface CurrentCommandBoxProps {
  process: ProcessInfo;
  processId: number;
  now: number;
  download: ArtifactDownloader;
  // The live command's workflow panel, absent unless the running command is the
  // LangGraph one; `expanded`/`onToggle` drive the box's own panel toggle.
  workflow?: WorkflowPanelState & { expanded: boolean; onToggle: () => void };
}

function CommandTiming({ commandStart, now }: { commandStart: number | null; now: number }) {
  return (
    <>
      {commandStart && (
        <div>{formatTimestamp(commandStart)}</div>
      )}
      {commandStart && (
        <div>{formatDuration(commandStart, now)}</div>
      )}
    </>
  );
}

// A "Show …" / "Hide …" link button for one of the box's expandable panels.
function PanelToggle({
  noun,
  icon: Icon,
  expanded,
  onToggle,
}: {
  noun: 'output' | 'workflow';
  icon: LucideIcon;
  expanded?: boolean;
  onToggle?: () => void;
}) {
  const label = `${expanded ? 'Hide' : 'Show'} ${noun}`;
  return (
    <Button
      variant="link"
      size="sm"
      className="h-auto p-0 font-mono text-muted-foreground hover:text-foreground"
      aria-label={label}
      aria-expanded={expanded}
      onClick={onToggle}
    >
      <Icon className="mr-1 h-3 w-3" aria-hidden="true" />
      {label}
    </Button>
  );
}

// The open workflow panel: the status once fetched, a loading line while the first fetch runs.
function LiveWorkflow({ status, loading }: WorkflowPanelState) {
  return status ? (
    <div className="mt-3 border-t pt-3">
      <WorkflowStatus status={status} />
    </div>
  ) : loading ? (
    <div className="mt-3 flex items-center gap-2 border-t pt-3 text-muted-foreground">
      <Loader2 className="h-4 w-4 animate-spin" aria-hidden="true" />
      Loading workflow status…
    </div>
  ) : null;
}

// The open output panel: the running command's artifact tabs.
function LiveOutput({
  processId,
  cmdIndex,
  kind,
  commandStart,
  download,
}: {
  processId: number;
  cmdIndex: number;
  kind: string | null;
  commandStart: number | null;
  download: ArtifactDownloader;
}) {
  // Memoized on the command, so the 1 s `now` tick leaves `memo(ArtifactOutputTabs)` holding.
  const artifacts = useMemo<CommandArtifacts>(
    () => ({
      processId,
      executionIndex: cmdIndex,
      stdoutPath: `cmd_${cmdIndex}.out`,
      stderrPath: `cmd_${cmdIndex}.err`,
    }),
    [processId, cmdIndex],
  );
  return (
    <div className="mt-3 border-t pt-3">
      <ArtifactOutputTabs
        artifacts={artifacts}
        download={download}
        kind={kind}
        enabled
        commandStart={commandStart}
      />
    </div>
  );
}

export function CurrentCommandBox({
  process,
  processId,
  now,
  download,
  workflow,
}: CurrentCommandBoxProps) {
  const [outputExpanded, setOutputExpanded] = useState(false);

  return (
    <div className="border rounded-lg p-4 bg-muted/30">
      <div className="flex items-center justify-between">
        <div className="flex items-center gap-2">
          <Loader2 className="h-4 w-4 animate-spin text-muted-foreground" aria-hidden="true" />
          <span className="font-medium">{process.currentCommand}</span>
          <span className="text-sm text-muted-foreground">Running...</span>
          <PanelToggle
            noun="output"
            icon={Eye}
            expanded={outputExpanded}
            onToggle={() => setOutputExpanded((v) => !v)}
          />
          {workflow && (
            <PanelToggle
              noun="workflow"
              icon={Workflow}
              expanded={workflow.expanded}
              onToggle={workflow.onToggle}
            />
          )}
        </div>
        <div className="text-sm text-muted-foreground text-right">
          <CommandTiming commandStart={process.currentCommandStart} now={now} />
        </div>
      </div>
      {outputExpanded && (
        <LiveOutput
          processId={processId}
          cmdIndex={process.currentCommandIndex ?? process.executions.length}
          kind={process.currentCommandKind ?? null}
          commandStart={process.currentCommandStart}
          download={download}
        />
      )}
      {workflow?.expanded && <LiveWorkflow status={workflow.status} loading={workflow.loading} />}
    </div>
  );
}
