'use client';

import { Suspense, useEffect, useState, type ComponentProps } from 'react';
import { useRouter, useSearchParams } from 'next/navigation';
import { useQueryClient } from '@tanstack/react-query';
import { useAuth } from '@/lib/auth/auth-context';
import { useInstances } from '@/lib/instances/use-instances';
import type { Instance, InstanceMode } from '@/lib/instances/store';
import type { LoginOutcome } from '@/lib/auth/auth-context';
import {
  isMixedContent,
  isOriginAllowed,
  normalizeBaseUrl,
} from '@/lib/instances/url';
import { activateInstance } from '@/lib/instances/activate';
import { appConfig } from '@/lib/config/app-config';
import { safeReturnPath } from '@/lib/auth/return-path';
import { useSsoReturn } from '@/lib/auth/sso-return';
import { getAuthMethods } from '@/lib/api/client';
import type { AuthMethodsResponse } from '@/types/homer';
import { EndpointField } from '@/components/auth/endpoint-field';
import { AuthModeToggle } from '@/components/auth/auth-mode-toggle';
import { SsoButton } from '@/components/auth/sso-button';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card';

// The URL's `endpoint`, else the active instance's, else empty.
function initialEndpoint(endpointParam: string | null, active: Instance | undefined): string {
  return endpointParam ?? active?.baseUrl ?? '';
}

function normalizeMode(raw: string | null | undefined): InstanceMode | null {
  return raw === 'cookie' || raw === 'bearer' ? raw : null;
}

// Always cookie unless bearer is allowed (ADR-0011).
function initialMode(
  allowBearer: boolean,
  raw: string | null | undefined,
  saved: InstanceMode | undefined,
): InstanceMode {
  return allowBearer ? (normalizeMode(raw) ?? saved ?? 'bearer') : 'cookie';
}

// The backend's default `server.loginRateLimit.refillPeriod` (ADR-0011); a cross-origin 429's
// Retry-After is not readable, so a server with another period re-arms on a premature retry.
const LOGIN_REFILL_PERIOD_SECONDS = 60;

const AUTH_METHODS_DEBOUNCE_MS = 300;

// Username (cookie mode only) and password, or the bearer token in its place.
function CredentialFields({
  bearerMode,
  username,
  password,
  onUsernameChange,
  onPasswordChange,
}: {
  bearerMode: boolean;
  username: string;
  password: string;
  onUsernameChange: (value: string) => void;
  onPasswordChange: (value: string) => void;
}) {
  return (
    <>
      {!bearerMode && (
        <div className="space-y-2">
          <Label htmlFor="username">Username</Label>
          <Input
            id="username"
            type="text"
            autoComplete="username"
            placeholder="Enter username"
            value={username}
            onChange={(e) => onUsernameChange(e.target.value)}
            required
          />
        </div>
      )}
      <div className="space-y-2">
        <Label htmlFor="password">{bearerMode ? 'Token' : 'Password'}</Label>
        <Input
          id="password"
          type="password"
          autoComplete={bearerMode ? 'off' : 'current-password'}
          placeholder={bearerMode ? 'Enter bearer token' : 'Enter password'}
          value={password}
          onChange={(e) => onPasswordChange(e.target.value)}
          required
        />
      </div>
    </>
  );
}

// Disabled while a login is in flight, during the post-429 cooldown, or while
// an untrusted link-seeded endpoint is unconfirmed.
function LoginButton({
  isLoading,
  cooldown,
  blocked,
}: {
  isLoading: boolean;
  cooldown: number;
  blocked: boolean;
}) {
  return (
    <Button
      type="submit"
      className="w-full"
      disabled={isLoading || cooldown > 0 || blocked}
    >
      {cooldown > 0 ? `Try again in ${cooldown}s` : isLoading ? 'Authenticating...' : 'Login'}
    </Button>
  );
}

// A URL-supplied endpoint outside the saved instances is attacker-suppliable (ADR-0011).
function endpointTrust(
  instances: Instance[],
  endpointParam: string | null,
  endpoint: string,
): { urlSeededUntrusted: boolean; requiresTrustConfirmation: boolean } {
  const seededEndpoint = (() => {
    if (!endpointParam) return null;
    try {
      return normalizeBaseUrl(endpointParam);
    } catch {
      return endpointParam;
    }
  })();
  const urlSeededUntrusted =
    seededEndpoint != null && !instances.some((i) => i.baseUrl === seededEndpoint);
  const currentEndpointTrusted = (() => {
    try {
      return instances.some((i) => i.baseUrl === normalizeBaseUrl(endpoint));
    } catch {
      return false;
    }
  })();
  return { urlSeededUntrusted, requiresTrustConfirmation: urlSeededUntrusted && !currentEndpointTrusted };
}

// The normalized endpoint to sign in against, or why the sign-in must not proceed.
function checkEndpoint(
  endpoint: string,
  allowedOrigins: string[],
  blocked: boolean,
): { baseUrl: string } | { error: string } {
  let baseUrl: string;
  try {
    baseUrl = normalizeBaseUrl(endpoint);
  } catch (err) {
    return { error: err instanceof Error ? err.message : 'Invalid endpoint URL' };
  }

  // An off-allowlist endpoint is refused before the request (ADR-0011).
  if (!isOriginAllowed(baseUrl, allowedOrigins)) {
    return { error: 'This endpoint is not in this console’s allowed backend list.' };
  }

  // The button is disabled until the endpoint is confirmed; this re-checks at submit (ADR-0011).
  if (blocked) {
    return { error: 'Confirm you trust this endpoint before signing in.' };
  }
  return { baseUrl };
}

// The error shown for a login that did not succeed.
function loginFailureMessage(outcome: Exclude<LoginOutcome, 'ok'>, bearerMode: boolean): string {
  if (outcome === 'rate-limited') return 'Too many login attempts. Please wait a moment before trying again.';
  if (outcome === 'error') return 'Could not reach the server. Check the instance endpoint and try again.';
  return bearerMode ? 'Invalid token. Please try again.' : 'Invalid credentials. Please try again.';
}

function LoginCardHeader({ bearerMode }: { bearerMode: boolean }) {
  return (
    <CardHeader>
      <CardTitle>Homer Console</CardTitle>
      <CardDescription>
        {bearerMode
          ? 'Choose an instance and enter your authentication token'
          : 'Choose an instance and sign in with your username and password'}
      </CardDescription>
    </CardHeader>
  );
}

function SessionExpiredNotice() {
  return (
    <div
      role="alert"
      className="mb-4 rounded-md border border-yellow-500/40 bg-yellow-500/10 p-3 text-sm text-yellow-700"
    >
      Your session expired. Please log in again.
    </div>
  );
}

// The neutral sibling of SessionExpiredNotice, for a reader who never had a session.
function SignInPrompt() {
  return (
    <div
      role="status"
      className="mb-4 rounded-md border border-border bg-muted p-3 text-sm text-muted-foreground"
    >
      Sign in to continue.
    </div>
  );
}

function LoginBanner({ expired, nextParam }: { expired: boolean; nextParam: string | null }) {
  if (expired) return <SessionExpiredNotice />;
  if (nextParam) return <SignInPrompt />;
  return null;
}

function SsoSection({
  baseUrl,
  methods,
  next,
  error,
}: {
  baseUrl: string | null;
  methods: AuthMethodsResponse | null;
  next: string | null;
  error: string;
}) {
  return (
    <>
      {baseUrl && methods?.oidc && (
        <SsoButton label={methods.oidc.label} baseUrl={baseUrl} next={next} />
      )}
      {error && <p className="text-sm text-destructive">{error}</p>}
    </>
  );
}

function PasswordSection({
  fields,
  error,
  submit,
}: {
  fields: ComponentProps<typeof CredentialFields>;
  error: string;
  submit: ComponentProps<typeof LoginButton>;
}) {
  return (
    <>
      <CredentialFields {...fields} />
      {error && <p className="text-sm text-destructive">{error}</p>}
      <LoginButton {...submit} />
    </>
  );
}

// The post-429 cooldown in seconds, ticking down to zero one second at a time.
function useCooldown() {
  const [cooldown, setCooldown] = useState(0);
  useEffect(() => {
    if (cooldown <= 0) return;
    const t = setTimeout(() => setCooldown((c) => c - 1), 1000);
    return () => clearTimeout(t);
  }, [cooldown]);
  return [cooldown, setCooldown] as const;
}

// The endpoint field's value, fold and trust confirmation, and what follows from them.
function useEndpointField(instances: Instance[], endpointParam: string | null, active: Instance | undefined) {
  const [endpoint, setEndpoint] = useState(initialEndpoint(endpointParam, active));
  const [showEndpoint, setShowEndpoint] = useState(false);
  const [trustConfirmed, setTrustConfirmed] = useState(false);
  const mixed = isMixedContent(endpoint);
  // Force the endpoint field open and warn on an untrusted link-seeded endpoint,
  // so the operator confirms the target before typing a password/token.
  const { urlSeededUntrusted, requiresTrustConfirmation } = endpointTrust(
    instances,
    endpointParam,
    endpoint,
  );
  const blocked = requiresTrustConfirmation && !trustConfirmed;
  const reveal = () => setShowEndpoint(true);
  const fieldProps = {
    // Folded by default; force open when something needs the operator's eyes on
    // the endpoint (mixed-content block, or an untrusted URL-seeded endpoint).
    visible: showEndpoint || mixed || urlSeededUntrusted,
    endpoint,
    onEndpointChange: (value: string) => {
      setEndpoint(value);
      setTrustConfirmed(false);
    },
    onShow: reveal,
    // Only a link-seeded endpoint needs the operator's confirmation.
    trust: requiresTrustConfirmation
      ? { confirmed: trustConfirmed, onConfirmedChange: setTrustConfirmed }
      : null,
    mixed,
  };
  return { endpoint, blocked, reveal, fieldProps };
}

type InstancesStore = ReturnType<typeof useInstances>;

type SearchParams = ReturnType<typeof useSearchParams>;

interface LoginAttempt {
  endpoint: string;
  blocked: boolean;
  mode: InstanceMode;
  username: string;
  password: string;
}

// The form's submit handler with its error and in-flight state: checks the
// endpoint, activates its instance, then logs in.
function useLoginSubmit({
  store,
  attempt,
  passwordHidden,
  returnPath,
  revealEndpoint,
  startCooldown,
}: {
  store: InstancesStore;
  attempt: LoginAttempt;
  // True while discovery hid the password section: no submit button is
  // rendered, so an implicit submit must not POST empty credentials.
  passwordHidden: boolean;
  returnPath: string | null;
  revealEndpoint: () => void;
  startCooldown: () => void;
}) {
  const { login } = useAuth();
  const queryClient = useQueryClient();
  const router = useRouter();
  const [error, setError] = useState('');
  const [isLoading, setIsLoading] = useState(false);
  const allowedOrigins = appConfig.api.allowedOrigins;

  const handleSubmit: NonNullable<ComponentProps<'form'>['onSubmit']> = async (e) => {
    e.preventDefault();
    setError('');
    if (passwordHidden) return;

    const checked = checkEndpoint(attempt.endpoint, allowedOrigins, attempt.blocked);
    if ('error' in checked) {
      revealEndpoint(); // reveal the field so the operator can fix it
      setError(checked.error);
      return;
    }
    activateInstance(store, checked.baseUrl, attempt.mode);
    // Drop anything cached for the prior instance before logging in.
    queryClient.clear();

    setIsLoading(true);
    const outcome = await login(attempt.username, attempt.password);
    setIsLoading(false);

    if (outcome === 'ok') {
      // Validated here, at the point of use: the path came from a link anyone
      // can craft, and it is about to steer the signed-in browser.
      router.push(safeReturnPath(returnPath));
      return;
    }
    if (outcome === 'rate-limited') startCooldown();
    setError(loginFailureMessage(outcome, attempt.mode === 'bearer'));
  };
  return { error, isLoading, handleSubmit };
}

function useAuthMethodsDiscovery(endpoint: string, blocked: boolean) {
  const checked = checkEndpoint(endpoint, appConfig.api.allowedOrigins, blocked);
  const baseUrl = 'baseUrl' in checked ? checked.baseUrl : null;
  const [discovered, setDiscovered] = useState<{
    baseUrl: string;
    methods: AuthMethodsResponse | null;
  } | null>(null);

  useEffect(() => {
    if (!baseUrl) return;
    const controller = new AbortController();
    const timer = setTimeout(() => {
      void getAuthMethods(baseUrl, controller.signal).then((methods) => {
        if (!controller.signal.aborted) setDiscovered({ baseUrl, methods });
      });
    }, AUTH_METHODS_DEBOUNCE_MS);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [baseUrl]);

  const methods = baseUrl && discovered?.baseUrl === baseUrl ? discovered.methods : null;
  return { baseUrl, methods };
}

function useSsoFlow({
  endpointField,
  instances,
  searchParams,
}: {
  endpointField: ReturnType<typeof useEndpointField>;
  instances: Instance[];
  searchParams: SearchParams;
}) {
  const { baseUrl, methods } = useAuthMethodsDiscovery(endpointField.endpoint, endpointField.blocked);
  const ssoError = useSsoReturn({ instances, searchParams });
  return { ssoBaseUrl: baseUrl, methods, ssoError };
}

function LoginForm() {
  const store = useInstances();
  const searchParams = useSearchParams();
  const expired = searchParams?.get('expired') === '1';
  const nextParam = searchParams?.get('next') ?? null;

  // Off: ignore any bearer request and never offer the toggle (ADR-0011).
  const allowBearer = appConfig.auth.allowBearer;
  const active = store.instances.find((i) => i.id === store.activeInstanceId);
  const endpointParam = searchParams?.get('endpoint') ?? null;
  const endpointField = useEndpointField(store.instances, endpointParam, active);
  const [mode, setMode] = useState<InstanceMode>(
    initialMode(allowBearer, searchParams?.get('mode'), active?.mode),
  );
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [cooldown, setCooldown] = useCooldown();
  const bearerMode = mode === 'bearer';
  const { ssoBaseUrl, methods, ssoError } = useSsoFlow({ endpointField, instances: store.instances, searchParams });
  // Discovery reported no password login: the credential fields and the submit
  // button are gone, so the form must not submit either.
  const passwordLoginHidden = !bearerMode && methods?.password === false;
  const { error, isLoading, handleSubmit } = useLoginSubmit({
    store,
    attempt: { endpoint: endpointField.endpoint, blocked: endpointField.blocked, mode, username, password },
    passwordHidden: passwordLoginHidden,
    returnPath: nextParam,
    revealEndpoint: endpointField.reveal,
    startCooldown: () => setCooldown(LOGIN_REFILL_PERIOD_SECONDS),
  });
  const fields = { bearerMode, username, password, onUsernameChange: setUsername, onPasswordChange: setPassword };
  const submit = { isLoading, cooldown, blocked: endpointField.blocked };

  return (
    <Card className="w-full max-w-md">
      <LoginCardHeader bearerMode={bearerMode} />
      <CardContent>
        <LoginBanner expired={expired} nextParam={nextParam} />
        <form onSubmit={handleSubmit} className="space-y-4">
          <EndpointField {...endpointField.fieldProps} bearerMode={bearerMode} />
          {allowBearer && <AuthModeToggle mode={mode} onModeChange={setMode} />}
          <SsoSection baseUrl={ssoBaseUrl} methods={methods} next={nextParam} error={ssoError} />
          {!passwordLoginHidden && <PasswordSection fields={fields} error={error} submit={submit} />}
        </form>
      </CardContent>
    </Card>
  );
}

export default function LoginPage() {
  return (
    <div className="flex min-h-screen items-center justify-center bg-background p-4">
      <Suspense fallback={null}>
        <LoginForm />
      </Suspense>
    </div>
  );
}
