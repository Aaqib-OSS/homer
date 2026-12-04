import { act, renderHook } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { HomerApiError } from '@/lib/api/client';
import { useRunActions } from './use-run-actions';

const pushMock = vi.hoisted(() => vi.fn());
vi.mock('next/navigation', () => ({ useRouter: () => ({ push: pushMock }) }));

const useKillProcessMock = vi.hoisted(() => vi.fn());
const useRetryProcessMock = vi.hoisted(() => vi.fn());
const useResumeProcessMock = vi.hoisted(() => vi.fn());
vi.mock('@/lib/api/queries', () => ({
  useKillProcess: useKillProcessMock,
  useRetryProcess: useRetryProcessMock,
  useResumeProcess: useResumeProcessMock,
}));

/** A mutation stub answering `mutateAsync` as given, with the state the alerts read. */
function mutation(mutateAsync: (id: number) => Promise<unknown>, extra: Record<string, unknown> = {}) {
  return { mutateAsync, isPending: false, isError: false, error: null, ...extra };
}

describe('useRunActions', () => {
  beforeEach(() => {
    pushMock.mockClear();
    useKillProcessMock.mockReturnValue(mutation(vi.fn().mockResolvedValue(undefined)));
    useRetryProcessMock.mockReturnValue(mutation(vi.fn().mockResolvedValue({ processId: 77 })));
    useResumeProcessMock.mockReturnValue(mutation(vi.fn().mockResolvedValue({ processId: 78 })));
  });

  it('arms the kill for the requested run and clears it once the kill answered', async () => {
    const mutateAsync = vi.fn().mockResolvedValue(undefined);
    useKillProcessMock.mockReturnValue(mutation(mutateAsync));
    const { result } = renderHook(() => useRunActions());

    act(() => result.current.requestKill(42));
    expect(result.current.killTargetId).toBe(42);

    await act(async () => {
      await result.current.confirmKill();
    });
    expect(mutateAsync).toHaveBeenCalledWith(42);
    expect(result.current.killTargetId).toBeNull();
  });

  it('kills nothing when no run was requested', async () => {
    const mutateAsync = vi.fn();
    useKillProcessMock.mockReturnValue(mutation(mutateAsync));
    const { result } = renderHook(() => useRunActions());

    await act(async () => {
      await result.current.confirmKill();
    });
    expect(mutateAsync).not.toHaveBeenCalled();
  });

  it('drops an armed kill on cancel without killing', () => {
    const mutateAsync = vi.fn();
    useKillProcessMock.mockReturnValue(mutation(mutateAsync));
    const { result } = renderHook(() => useRunActions());

    act(() => result.current.requestKill(42));
    act(() => result.current.cancelKill());
    expect(result.current.killTargetId).toBeNull();
    expect(mutateAsync).not.toHaveBeenCalled();
  });

  it('catches a refused kill, exposing it through the mutation instead of throwing', async () => {
    const error = vi.spyOn(console, 'error').mockImplementation(() => {});
    const refusal = new HomerApiError('x', { status: 403, statusText: 'Forbidden' });
    const mutateAsync = vi.fn().mockRejectedValue(refusal);
    useKillProcessMock.mockReturnValue(mutation(mutateAsync, { isError: true, error: refusal }));
    const { result } = renderHook(() => useRunActions());

    act(() => result.current.requestKill(42));
    await act(async () => {
      await result.current.confirmKill();
    });

    expect(result.current.killTargetId).toBeNull();
    expect(result.current.killProcess.error).toBe(refusal);
    expect(error).not.toHaveBeenCalled();
    error.mockRestore();
  });

  it('exposes the kill dialog props, closing them with the armed target', () => {
    const { result } = renderHook(() => useRunActions());

    expect(result.current.killDialogProps).toMatchObject({ processId: null, open: false, pending: false });

    act(() => result.current.requestKill(42));
    expect(result.current.killDialogProps).toMatchObject({ processId: 42, open: true });

    act(() => result.current.killDialogProps.onOpenChange(false));
    expect(result.current.killTargetId).toBeNull();
  });

  it('retries the run and opens the run it started', async () => {
    const mutateAsync = vi.fn().mockResolvedValue({ processId: 77 });
    useRetryProcessMock.mockReturnValue(mutation(mutateAsync));
    const { result } = renderHook(() => useRunActions());

    await act(async () => {
      await result.current.retry(42);
    });
    expect(mutateAsync).toHaveBeenCalledWith(42);
    expect(pushMock).toHaveBeenCalledWith('/processes/77');
  });

  it('resumes the run and opens the run it started', async () => {
    const mutateAsync = vi.fn().mockResolvedValue({ processId: 78 });
    useResumeProcessMock.mockReturnValue(mutation(mutateAsync));
    const { result } = renderHook(() => useRunActions());

    await act(async () => {
      await result.current.resume(42);
    });
    expect(mutateAsync).toHaveBeenCalledWith(42);
    expect(pushMock).toHaveBeenCalledWith('/processes/78');
  });

  it('exposes a failed retry without navigating or logging it', async () => {
    const error = vi.spyOn(console, 'error').mockImplementation(() => {});
    const failure = new HomerApiError('x', { status: 500, statusText: 'Internal Server Error' });
    const mutateAsync = vi.fn().mockRejectedValue(failure);
    useRetryProcessMock.mockReturnValue(mutation(mutateAsync, { isError: true, error: failure }));
    const { result } = renderHook(() => useRunActions());

    await act(async () => {
      await result.current.retry(42);
    });
    expect(pushMock).not.toHaveBeenCalled();
    expect(result.current.retryProcess.error).toBe(failure);
    expect(error).not.toHaveBeenCalled();
    error.mockRestore();
  });

  it('exposes a failed resume without navigating or logging it', async () => {
    const error = vi.spyOn(console, 'error').mockImplementation(() => {});
    const failure = new HomerApiError('x', { status: 409, statusText: 'Conflict' });
    const mutateAsync = vi.fn().mockRejectedValue(failure);
    useResumeProcessMock.mockReturnValue(mutation(mutateAsync, { isError: true, error: failure }));
    const { result } = renderHook(() => useRunActions());

    await act(async () => {
      await result.current.resume(42);
    });
    expect(pushMock).not.toHaveBeenCalled();
    expect(result.current.resumeProcess.error).toBe(failure);
    expect(error).not.toHaveBeenCalled();
    error.mockRestore();
  });
});
