import { describe, it, expect, vi } from 'vitest';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { StreamBanner } from './stream-banner';

describe('StreamBanner', () => {
  it('renders nothing while the stream is open', () => {
    const { container } = render(<StreamBanner state="open" onReconnect={() => {}} />);
    expect(container.firstChild).toBeNull();
  });

  it('alerts while the stream is reconnecting', () => {
    render(<StreamBanner state="retrying" onReconnect={() => {}} />);

    const banner = screen.getByRole('alert');
    expect(banner).toHaveTextContent('Reconnecting to live updates');
    expect(screen.queryByRole('button', { name: 'Reconnect' })).not.toBeInTheDocument();
  });

  it('says live updates stopped and offers Reconnect while the stream is dead', () => {
    render(<StreamBanner state="dead" onReconnect={() => {}} />);

    const banner = screen.getByRole('alert');
    expect(banner).toHaveTextContent('Live updates have stopped');
    expect(screen.getByRole('button', { name: 'Reconnect' })).toBeInTheDocument();
  });

  it('shows the stopped text without Reconnect when the dead stream is not reconnectable (401)', () => {
    render(<StreamBanner state="dead" reconnectable={false} onReconnect={() => {}} />);

    const banner = screen.getByRole('alert');
    expect(banner).toHaveTextContent('Live updates have stopped');
    expect(screen.queryByRole('button', { name: 'Reconnect' })).not.toBeInTheDocument();
  });

  it('calls onReconnect when Reconnect is clicked', async () => {
    const onReconnect = vi.fn();
    render(<StreamBanner state="dead" onReconnect={onReconnect} />);

    await userEvent.click(screen.getByRole('button', { name: 'Reconnect' }));

    expect(onReconnect).toHaveBeenCalledTimes(1);
  });

  it('shows only the fixed state text, never an error or token string', () => {
    const { container } = render(<StreamBanner state="dead" onReconnect={() => {}} />);

    expect(container.textContent).toBe('Live updates have stopped — the view may be out of date.Reconnect');
  });
});
