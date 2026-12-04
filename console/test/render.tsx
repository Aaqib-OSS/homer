import type { ReactElement, ReactNode } from 'react';
import { render } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { AuthProvider } from '@/lib/auth/auth-context';

/** A query client for one test: no retries, so a failed request fails its query at once. */
function testQueryClient(): QueryClient {
  return new QueryClient({ defaultOptions: { queries: { retry: false } } });
}

export interface ProviderOptions {
  /** Defaults to a fresh {@link testQueryClient}. */
  client?: QueryClient;
  /** Wraps `ui` in the real `AuthProvider`, which probes the active instance through the API client. */
  auth?: boolean;
}

/** Renders `ui` under the query client, and optionally the auth provider, a page gets from `app/providers.tsx`; `rerender` keeps them. */
export function renderWithProviders(ui: ReactElement, { client = testQueryClient(), auth = false }: ProviderOptions = {}) {
  const wrapper = ({ children }: { children: ReactNode }) => (
    <QueryClientProvider client={client}>{auth ? <AuthProvider>{children}</AuthProvider> : children}</QueryClientProvider>
  );
  return { client, ...render(ui, { wrapper }) };
}
