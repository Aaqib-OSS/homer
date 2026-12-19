'use client';

import { useInstances } from '@/lib/instances/use-instances';
import { activateInstance } from '@/lib/instances/activate';
import { ssoReturnUrl } from '@/lib/auth/return-path';
import { Button } from '@/components/ui/button';

/**
 * Starts the backend's OIDC login flow for `baseUrl`, saving the instance as a
 * cookie instance first; the label is rendered verbatim as text.
 */
function oidcLoginUrl(baseUrl: string, returnTo: string): string {
  return `${baseUrl}/api/v1/auth/oidc/login?returnTo=${encodeURIComponent(returnTo)}`;
}

export function SsoButton({
  label,
  baseUrl,
  next,
}: {
  label: string;
  baseUrl: string;
  next?: string | null;
}) {
  const store = useInstances();

  const handleClick = () => {
    activateInstance(store, baseUrl, 'cookie');
    const returnTo = ssoReturnUrl(window.location.origin, baseUrl, next);
    window.location.assign(oidcLoginUrl(baseUrl, returnTo));
  };

  return (
    <Button type="button" variant="outline" className="w-full" onClick={handleClick}>
      {label}
    </Button>
  );
}
