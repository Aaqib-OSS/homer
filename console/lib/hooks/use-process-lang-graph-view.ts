'use client';

import { useProcessLangGraph } from '@/lib/api/queries';
import type { ProcessInfo } from '@/types/homer';

/** A failed, killed or lost run is the one Resume is offered for. */
function isResumeEligible(process: ProcessInfo | undefined): boolean {
  return process?.status === 'FAILED' || process?.status === 'KILLED' || process?.status === 'UNKNOWN';
}

function probeEnabled(
  process: ProcessInfo | undefined,
  resumeEligible: boolean,
  anyExpanded: boolean,
): boolean {
  return !!process && (resumeEligible || anyExpanded || !!process.currentCommand);
}

/**
 * The process detail page's two LangGraph queries — the cheap probe and the
 * full status — and what the page derives from them: Resume eligibility,
 * whether the live command is the LangGraph one, and the LangGraph label.
 */
export function useProcessLangGraphView({
  processId,
  process,
  anyExpanded,
  liveWorkflowExpanded,
}: {
  processId: number;
  process: ProcessInfo | undefined;
  anyExpanded: boolean;
  liveWorkflowExpanded: boolean;
}) {
  const resumeEligible = isResumeEligible(process);
  // Artifact-only probe: Resume visibility and the LangGraph command's label.
  // The artifact exists before the graph starts, so it is enabled mid-run.
  const lgProbe = useProcessLangGraph(processId, {
    graph: false,
    enabled: probeEnabled(process, resumeEligible, anyExpanded),
  });
  const liveIsLangGraph =
    !!process?.currentCommand && process.currentCommand === lgProbe.data?.label;
  const liveWorkflowOpen = liveWorkflowExpanded && liveIsLangGraph;
  // Polled while an item or the live workflow is open, whether or not this
  // process is active: its thread may still advance in later segments.
  const lgStatusOpen = anyExpanded || liveWorkflowOpen;
  const lgStatus = useProcessLangGraph(processId, {
    graph: true,
    enabled: !!process && lgStatusOpen,
    refetchInterval: lgStatusOpen ? 5000 : false,
  });
  const lgLabel = lgStatus.data?.label ?? lgProbe.data?.label;

  return { resumeEligible, lgProbe, lgStatus, liveIsLangGraph, liveWorkflowOpen, lgLabel };
}
