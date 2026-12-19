import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import { SsoButton } from './sso-button';
import {
  getActiveInstance,
  getInstances,
  resetInstancesStoreForTests,
} from '@/lib/instances/store';

const originalLocation = window.location;

describe('SsoButton', () => {
  beforeEach(() => {
    resetInstancesStoreForTests();
  });

  afterEach(() => {
    Object.defineProperty(window, 'location', { configurable: true, value: originalLocation });
  });

  function mockLocation(assign: ReturnType<typeof vi.fn>) {
    Object.defineProperty(window, 'location', {
      configurable: true,
      value: { origin: 'http://console.test', protocol: 'http:', assign },
    });
  }

  it('renders the discovered label verbatim without a prefix', () => {
    render(<SsoButton label="Sign in with SSO" baseUrl="https://sso.example" />);

    const button = screen.getByRole('button', { name: 'Sign in with SSO' });
    expect(button).toHaveAttribute('type', 'button');
    expect(button.textContent).toBe('Sign in with SSO');
  });

  it.each([
    '<script>window.__ssoXss = 1</script>',
    '<img src=x onerror="window.__ssoXss = 1">',
  ])('renders hostile label %s as inert text', (label) => {
    const { container } = render(<SsoButton label={label} baseUrl="https://sso.example" />);

    const button = screen.getByRole('button', { name: label });
    expect(button.textContent).toBe(label);
    expect(container.querySelector('script')).toBeNull();
    expect(container.querySelector('img')).toBeNull();
    expect((window as Window & { __ssoXss?: number }).__ssoXss).toBeUndefined();
  });

  it('saves the instance in cookie mode and assigns the encoded OIDC login URL', () => {
    const assign = vi.fn();
    mockLocation(assign);
    render(
      <SsoButton label="Sign in with SSO" baseUrl="https://sso.example" next="/agents/deploy" />,
    );

    fireEvent.click(screen.getByRole('button', { name: 'Sign in with SSO' }));

    expect(getInstances()).toContainEqual(
      expect.objectContaining({ baseUrl: 'https://sso.example', mode: 'cookie' }),
    );
    expect(getActiveInstance()).toMatchObject({
      baseUrl: 'https://sso.example',
      mode: 'cookie',
    });
    const returnUrl = `http://console.test/login?${new URLSearchParams({
      endpoint: 'https://sso.example',
      next: '/agents/deploy',
    })}`;
    expect(assign).toHaveBeenCalledWith(
      `https://sso.example/api/v1/auth/oidc/login?returnTo=${encodeURIComponent(returnUrl)}`,
    );
  });

  it('omits next from returnTo when none is given', () => {
    const assign = vi.fn();
    mockLocation(assign);
    render(<SsoButton label="SSO" baseUrl="https://sso.example" />);

    fireEvent.click(screen.getByRole('button', { name: 'SSO' }));

    const returnUrl = 'http://console.test/login?endpoint=https%3A%2F%2Fsso.example';
    expect(assign).toHaveBeenCalledWith(
      `https://sso.example/api/v1/auth/oidc/login?returnTo=${encodeURIComponent(returnUrl)}`,
    );
  });
});
