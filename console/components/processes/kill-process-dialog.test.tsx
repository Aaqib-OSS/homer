import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it, vi } from 'vitest';
import { KillProcessDialog } from './kill-process-dialog';

function renderDialog(open = true, pending = false) {
  const onOpenChange = vi.fn();
  const onConfirm = vi.fn();
  render(
    <KillProcessDialog
      processId={42}
      open={open}
      pending={pending}
      onOpenChange={onOpenChange}
      onConfirm={onConfirm}
    />,
  );
  return { onOpenChange, onConfirm };
}

describe('KillProcessDialog', () => {
  it('names the run the caller asked to kill', () => {
    renderDialog();
    expect(screen.getByText(/kill process 42/i)).toBeInTheDocument();
  });

  it('shows nothing while it is closed', () => {
    renderDialog(false);
    expect(screen.queryByRole('button', { name: 'Kill Process' })).not.toBeInTheDocument();
  });

  it('confirms the kill from its Kill Process button', async () => {
    const { onConfirm, onOpenChange } = renderDialog();
    await userEvent.click(screen.getByRole('button', { name: 'Kill Process' }));
    expect(onConfirm).toHaveBeenCalledTimes(1);
    expect(onOpenChange).not.toHaveBeenCalled();
  });

  it('closes without killing from Cancel', async () => {
    const { onConfirm, onOpenChange } = renderDialog();
    await userEvent.click(screen.getByRole('button', { name: 'Cancel' }));
    expect(onOpenChange).toHaveBeenCalledWith(false);
    expect(onConfirm).not.toHaveBeenCalled();
  });

  it('holds Kill disabled while the kill is in flight', async () => {
    const { onConfirm } = renderDialog(true, true);
    const kill = screen.getByRole('button', { name: 'Kill Process' });
    expect(kill).toBeDisabled();

    await userEvent.click(kill);
    expect(onConfirm).not.toHaveBeenCalled();
  });
});
