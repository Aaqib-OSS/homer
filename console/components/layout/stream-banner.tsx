'use client';

import type { StreamState } from '@/lib/api/sse';

/**
 * Live-updates health on every dashboard page: while the global SSE stream is retrying
 * or has given up, the run list and detail can be stale. Fixed brand colors, not theme
 * tokens, so the alarm reads the same under every theme.
 */
export function StreamBanner({
  state,
  reconnectable = true,
  onReconnect,
}: {
  state: StreamState;
  /** False when the stream died of a 401: the button would be a permanent no-op. */
  reconnectable?: boolean;
  onReconnect: () => void;
}) {
  if (state === 'open') return null;
  const dead = state === 'dead';

  return (
    <div
      className={`flex items-center justify-between gap-4 border-b px-4 py-2 text-sm font-medium ${
        dead
          ? 'border-red-500 bg-red-500/10 text-red-600'
          : 'border-amber-500 bg-amber-500/10 text-amber-600'
      }`}
      role="alert"
      aria-label="Live updates"
    >
      <span>
        {dead
          ? 'Live updates have stopped — the view may be out of date.'
          : 'Reconnecting to live updates…'}
      </span>
      {dead && reconnectable && (
        <button
          type="button"
          onClick={onReconnect}
          className="shrink-0 rounded border border-red-600 px-2 py-0.5 text-xs font-semibold text-red-600 hover:bg-red-600/10"
        >
          Reconnect
        </button>
      )}
    </div>
  );
}
