'use client';

import { Button } from '@/components/ui/button';
import { FileDown, RotateCcw, StepForward } from 'lucide-react';
import type { ProcessInfo } from '@/types/homer';
import { useCan } from '@/lib/auth/use-can';
import { isActiveStatus, isRetryableStatus } from '@/lib/utils/process';

/** A gated action's callback and its in-flight state. */
export interface RunAction {
  onClick: () => void;
  pending: boolean;
}

interface ProcessActionsProps {
  process: ProcessInfo;
  onDownloadArtifactClick: () => void;
  onKillClick: () => void;
  retry: RunAction;
  resume: RunAction | null;
}

export function ProcessActions({
  process,
  onDownloadArtifactClick,
  onKillClick,
  retry,
  resume,
}: ProcessActionsProps) {
  const cap = useCan();
  const canKill = isActiveStatus(process.status) && cap.canKillProcess(process);
  const canRetry = isRetryableStatus(process.status) && cap.canRetryProcess(process);
  const resumeAction = resume !== null && cap.canRetryProcess(process) ? resume : null;

  return (
    <>
      <Button
        variant="outline"
        size="default"
        onClick={onDownloadArtifactClick}
        aria-label={`Download artifact for process ${process.id}`}
      >
        <FileDown className="mr-2 h-4 w-4" aria-hidden="true" />
        Download Artifact
      </Button>
      {canRetry && (
        <Button
          variant="outline"
          onClick={retry.onClick}
          disabled={retry.pending}
          aria-label={`Retry process ${process.id}`}
        >
          <RotateCcw className="mr-2 h-4 w-4" aria-hidden="true" />
          Retry
        </Button>
      )}
      {resumeAction && (
        <Button
          variant="outline"
          onClick={resumeAction.onClick}
          disabled={resumeAction.pending}
          aria-label={`Resume process ${process.id}`}
        >
          <StepForward className="mr-2 h-4 w-4" aria-hidden="true" />
          Resume
        </Button>
      )}
      {canKill && (
        <Button
          variant="destructive"
          onClick={onKillClick}
          aria-label={`Kill process ${process.id}`}
        >
          Kill Process
        </Button>
      )}
    </>
  );
}
