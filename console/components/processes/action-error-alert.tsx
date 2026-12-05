import { API_REJECTED, describeApiError } from '@/lib/api/errors';

/**
 * The banner shown when a process action (Kill, Retry, Resume) failed; renders nothing
 * otherwise. A refusal reads as {@link API_REJECTED} whether it was a 403 or an
 * ownership 404, so a run the caller cannot see is worded like one it may not touch.
 */
export function ActionErrorAlert({
  action,
  isError,
  error,
}: {
  action: string;
  isError: boolean;
  error: unknown;
}) {
  if (!isError) return null;
  return (
    <div
      className="rounded-lg border border-destructive bg-destructive/10 p-3 text-sm text-destructive"
      role="alert"
    >
      {`${action} failed: ${describeApiError(error, API_REJECTED)}`}
    </div>
  );
}
