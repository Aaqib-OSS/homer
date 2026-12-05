import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { HomerApiError } from '@/lib/api/client';
import { API_REJECTED } from '@/lib/api/errors';
import { ActionErrorAlert } from './action-error-alert';

describe('ActionErrorAlert', () => {
  it('renders nothing while the action has not failed', () => {
    const { container } = render(<ActionErrorAlert action="Retry" isError={false} error={new Error('boom')} />);
    expect(container).toBeEmptyDOMElement();
  });

  it("names the action and shows the error's message", () => {
    render(<ActionErrorAlert action="Retry" isError error={new Error('agent is gone')} />);
    expect(screen.getByRole('alert')).toHaveTextContent('Retry failed: agent is gone');
  });

  it('falls back to a generic message for a non-Error failure', () => {
    render(<ActionErrorAlert action="Resume" isError error="nope" />);
    expect(screen.getByRole('alert')).toHaveTextContent('Resume failed: Unknown error');
  });

  // A run the caller may not touch and one it cannot see must read alike (ADR-0038).
  it.each([403, 404])('words a %i refusal the same, hiding whether the run exists', (status) => {
    render(
      <ActionErrorAlert
        action="Kill"
        isError
        error={new HomerApiError('x', { status, statusText: 'Conflict' })}
      />,
    );
    expect(screen.getByRole('alert')).toHaveTextContent(`Kill failed: ${API_REJECTED}`);
  });

  it('names the HTTP status of a refusal that is neither auth nor not-found', () => {
    render(
      <ActionErrorAlert
        action="Kill"
        isError
        error={new HomerApiError('x', { status: 409, statusText: 'Conflict' })}
      />,
    );
    expect(screen.getByRole('alert')).toHaveTextContent(
      'Kill failed: The API request failed with HTTP 409 Conflict.',
    );
  });

  it('never renders the raw message of an API failure', () => {
    const error = new HomerApiError('boom at /api/v1/kill/7?token=tok-secret', { status: 500 });
    render(<ActionErrorAlert action="Kill" isError error={error} />);
    expect(screen.getByRole('alert')).not.toHaveTextContent('tok-secret');
  });
});
