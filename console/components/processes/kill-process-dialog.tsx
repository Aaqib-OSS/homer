'use client';

import { Button } from '@/components/ui/button';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';

/**
 * The one kill confirmation, shared by the run page and the process table: it names the
 * run the caller asked to kill and holds Kill disabled while that request is in flight.
 */
export function KillProcessDialog({
  processId,
  open,
  pending,
  onOpenChange,
  onConfirm,
}: {
  processId: number | null;
  open: boolean;
  pending: boolean;
  onOpenChange: (open: boolean) => void;
  onConfirm: () => void;
}) {
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent aria-describedby="kill-process-desc">
        <DialogHeader>
          <DialogTitle>Confirm Kill Process</DialogTitle>
          <DialogDescription id="kill-process-desc">
            Are you sure you want to kill process {processId}? This action cannot be undone.
          </DialogDescription>
        </DialogHeader>
        <DialogFooter>
          <Button variant="outline" onClick={() => onOpenChange(false)}>
            Cancel
          </Button>
          <Button variant="destructive" onClick={onConfirm} disabled={pending}>
            Kill Process
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
