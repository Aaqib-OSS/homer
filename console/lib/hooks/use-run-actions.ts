'use client';

import { useState } from 'react';
import { useRouter } from 'next/navigation';
import { useKillProcess, useResumeProcess, useRetryProcess } from '@/lib/api/queries';

/**
 * Kill, Retry and Resume for one run or a list row: `requestKill(id)` arms the kill
 * confirmation for that run, `retry(id)`/`resume(id)` open the run they start. A refused
 * action is left to the caller's alert through its mutation's `isError`/`error`, never logged.
 */
export function useRunActions() {
  const router = useRouter();
  const killProcess = useKillProcess();
  const retryProcess = useRetryProcess();
  const resumeProcess = useResumeProcess();
  const [killTargetId, setKillTargetId] = useState<number | null>(null);

  const requestKill = (id: number) => setKillTargetId(id);

  const cancelKill = () => setKillTargetId(null);

  const confirmKill = async () => {
    if (killTargetId === null) return;
    try {
      await killProcess.mutateAsync(killTargetId);
    } catch {
      // Surfaced by the caller's Kill alert through killProcess.error.
    } finally {
      // Closed either way, so the alert is not left behind a modal.
      setKillTargetId(null);
    }
  };

  const retry = async (id: number) => {
    try {
      const { processId: newId } = await retryProcess.mutateAsync(id);
      router.push(`/processes/${newId}`);
    } catch {
      // Surfaced by the caller's Retry alert through retryProcess.error.
    }
  };

  const resume = async (id: number) => {
    try {
      const { processId: newId } = await resumeProcess.mutateAsync(id);
      router.push(`/processes/${newId}`);
    } catch {
      // Surfaced by the caller's Resume alert through resumeProcess.error.
    }
  };

  /** The confirmation dialog's props, so a page and the list mount one dialog the same way. */
  const killDialogProps = {
    processId: killTargetId,
    open: killTargetId !== null,
    pending: killProcess.isPending,
    onOpenChange: (open: boolean) => {
      if (!open) cancelKill();
    },
    onConfirm: confirmKill,
  };

  return {
    killProcess,
    retryProcess,
    resumeProcess,
    killTargetId,
    requestKill,
    cancelKill,
    confirmKill,
    retry,
    resume,
    killDialogProps,
  };
}
