import { appConfig } from '@/lib/config/app-config';
import {
  activeBaseUrl,
  activeMode,
  getActiveInstance,
  getActiveToken,
  getInstanceToken,
  type Instance,
} from '@/lib/instances/store';
import { notifyAuthExpired } from '@/lib/auth/auth-expired-bus';
import type {
  AnswerQuestionRequest,
  ProcessListResponse,
  ProcessInfo,
  AgentsListResponse,
  ProcessStatusResponse,
  HeartbeatResponse,
  HealthResponse,
  CostsResponse,
  MonthlyCostsResponse,
  TotalCostsResponse,
  CostByTagResponse,
  ProcessFilters,
  AgentExecutionResponse,
  AgentLoadErrorsResponse,
  AgentReloadResult,
  AgentFileListResponse,
  AgentFileContentResponse,
  AgentFileWriteRequest,
  AgentFileWriteResponse,
  ArtifactContent,
  ArtifactDownload,
  ArtifactListing,
  CreateAgentRequest,
  CreateAgentResponse,
  DebugAgentRequest,
  LoginRequest,
  LoginResponse,
  MeResponse,
  Question,
  RunMessage,
  RunMessagesListResponse,
  SendRunMessageRequest,
  QuestionsListResponse,
  QuestionStatus,
  ContinuationsListResponse,
  ContinuationStatus,
  LangGraphGraphInfo,
  LangGraphRunStatus,
  RunnersStatusResponse,
  RunnerQueueStatusResponse,
} from '@/types/homer';
import { extractFilename } from '@/lib/utils/download';
import { readCappedBody } from './bounded-body';
import { processFilterParams } from './process-filters';

/**
 * Custom header required by the backend CSRF guard on cookie-auth requests
 * (ADR-0016). Sent on every request — harmless in bearer mode; a cross-site
 * request cannot set it, which is the point.
 */
export const CSRF_HEADER = 'X-Homer-CSRF';

// 401 from the auth probe or login means anon or bad credentials, not an expired
// session; firing the bus there loops the expiry recovery.
const AUTH_BUS_EXEMPT = ['/api/v1/auth/me', '/api/v1/auth/login'];

export interface ExecuteAgentOptions {
  queryParams?: Record<string, string>;
  body?: Record<string, unknown> | null;
  headers?: Record<string, string>;
}

/**
 * Path (with query string) of `POST /api/v1/agent/{name}`: the agent name is
 * URL-encoded, and a query parameter whose value is blank is left out. Shared by
 * the client and the copy-as-curl command so both target the same URL.
 */
export function agentExecutionPath(
  agentName: string,
  queryParams: Record<string, string> = {},
): string {
  const qs = new URLSearchParams();
  Object.entries(queryParams).forEach(([k, v]) => {
    if (v.trim()) qs.append(k, v);
  });
  const queryString = qs.toString();
  return `/api/v1/agent/${encodeURIComponent(agentName)}${queryString ? `?${queryString}` : ''}`;
}

/**
 * Why a request failed without an HTTP status: the client timeout fired, the
 * fetch itself was rejected (down, unreachable, or blocked by CORS — the browser
 * does not say which), or a response arrived that could not be read.
 */
export type TransportFailure = 'timeout' | 'unreachable' | 'invalid-response';

class HomerApiError extends Error {
  public failure?: TransportFailure;
  public status?: number;
  public statusText?: string;
  public body?: unknown;

  constructor(
    message: string,
    { status, statusText, body }: { status?: number; statusText?: string; body?: unknown } = {},
  ) {
    super(message);
    this.name = 'HomerApiError';
    this.status = status;
    this.statusText = statusText;
    this.body = body;
  }
}

/** The JSON body of a failed response, or `undefined` when it has none. */
async function readErrorBody(response: Response): Promise<unknown> {
  try {
    return await response.clone().json();
  } catch {
    return undefined;
  }
}

function notifyIfSessionExpired(status: number, endpoint: string): void {
  if (status === 401 && appConfig.auth.enabled && !AUTH_BUS_EXEMPT.includes(endpoint)) {
    notifyAuthExpired('http-401');
  }
}

// CWE-400: the artifact body is attacker-controlled and the console renders it, so
// the view reads at most this many bytes; `downloadArtifact` still returns it whole.
export const MAX_ARTIFACT_VIEW_BYTES = 2 * 1024 * 1024;

// CWE-400: the client timeout covers response headers only, so the artifact view
// bounds its own body read and aborts rather than wait forever (ADR-0047 rule 5).
export const ARTIFACT_VIEW_TIMEOUT_MS = 30_000;

/** The one failed-response path: read the body, fire the expiry bus, throw the wrapped error. */
async function failOnError(response: Response, endpoint: string): Promise<never> {
  const body = await readErrorBody(response);
  notifyIfSessionExpired(response.status, endpoint);
  throw new HomerApiError(`API request failed: ${response.statusText}`, {
    status: response.status,
    statusText: response.statusText,
    body,
  });
}

class HomerApiClient {
  private timeout: number;

  constructor() {
    this.timeout = appConfig.api.timeout;
  }

  /**
   * Base URL of the active instance, resolved per request (not frozen at
   * construction) so switching the active instance retargets every call.
   */
  private get baseUrl(): string {
    return activeBaseUrl();
  }

  public getAuthToken(): string | null {
    if (typeof window === 'undefined') return null;
    if (activeMode() !== 'bearer') return null;
    return getActiveToken();
  }

  /**
   * `{ Authorization: 'Bearer …' }` in bearer mode with a token, else empty.
   * Spread it last into a request's headers so a caller cannot override it.
   */
  public authorizationHeader(): Record<string, string> {
    return this.authorizationHeaderFor(getActiveInstance());
  }

  /**
   * `{ Authorization: 'Bearer …' }` for the given instance's mode and token,
   * else empty. Lets a bound SSE stream carry its own instance's credentials.
   */
  public authorizationHeaderFor(instance: Instance): Record<string, string> {
    const token = instance.mode === 'bearer' ? getInstanceToken(instance.id) : null;
    return appConfig.auth.enabled && instance.mode === 'bearer' && token
      ? { Authorization: `Bearer ${token}` }
      : {};
  }

  /**
   * `credentials: 'include'` in cookie mode, so the browser sends the active
   * instance's session cookie cross-origin; bearer mode sends the header instead.
   */
  private credentials(): RequestCredentials | undefined {
    return activeMode() === 'cookie' ? 'include' : undefined;
  }

  private async request<T>(
    endpoint: string,
    options: RequestInit = {}
  ): Promise<T> {
    return this.send(endpoint, {
      options,
      defaultHeaders: { 'Content-Type': 'application/json' },
      read: async (response) => {
        if (!response.ok) await failOnError(response, endpoint);

        if (response.status === 204) {
          return undefined as T;
        }

        return await response.json();
      },
    });
  }

  private async requestBlob(
    endpoint: string,
    options: RequestInit = {}
  ): Promise<{ blob: Blob; headers: Headers }> {
    return this.send(endpoint, {
      options,
      defaultHeaders: {},
      read: async (response) => {
        if (!response.ok) await failOnError(response, endpoint);

        const blob = await response.blob();
        return { blob, headers: response.headers };
      },
    });
  }

  /** Like {@link requestBlob}, for a body read as text; the response's headers come with it. */
  private async requestText(
    endpoint: string,
    options: RequestInit = {}
  ): Promise<{ text: string; headers: Headers }> {
    return this.send(endpoint, {
      options,
      defaultHeaders: {},
      read: async (response) => {
        if (!response.ok) await failOnError(response, endpoint);

        return { text: await response.text(), headers: response.headers };
      },
    });
  }

  /**
   * Fetches `endpoint` on the active instance with the CSRF and auth headers and
   * the client timeout (fetch only, not `read`), then passes the response to
   * `read`; any failure surfaces as a {@link HomerApiError}.
   */
  private async send<T>(
    endpoint: string,
    {
      options,
      defaultHeaders,
      read,
    }: {
      options: RequestInit;
      defaultHeaders: Record<string, string>;
      read: (response: Response) => Promise<T>;
    },
  ): Promise<T> {
    const url = `${this.baseUrl}${endpoint}`;

    const headers: Record<string, string> = {
      ...defaultHeaders,
      [CSRF_HEADER]: '1',
      ...(options.headers as Record<string, string>),
      ...this.authorizationHeader(),
    };

    const controller = new AbortController();
    const timeoutId = setTimeout(() => controller.abort(), this.timeout);
    let responded = false;

    try {
      const response = await fetch(url, {
        ...options,
        headers,
        credentials: this.credentials(),
        signal: controller.signal,
      });

      clearTimeout(timeoutId);
      responded = true;

      return await read(response);
    } catch (error) {
      clearTimeout(timeoutId);
      throw toHomerApiError(error, responded);
    }
  }

  async getProcesses(filters?: ProcessFilters): Promise<ProcessListResponse> {
    const params = processFilterParams(filters);

    params.append('order', filters?.order || 'desc');
    params.append('limit', String(filters?.limit || appConfig.pagination.defaultLimit));
    params.append('offset', String(filters?.offset || 0));

    const queryString = params.toString();
    return this.request<ProcessListResponse>(
      `/api/v1/status/all${queryString ? `?${queryString}` : ''}`
    );
  }

  async getProcess(id: number): Promise<ProcessInfo> {
    return this.request<ProcessInfo>(`/api/v1/status/${id}`);
  }

  async getAgents(): Promise<AgentsListResponse> {
    return this.request<AgentsListResponse>('/api/v1/agents');
  }

  async getAgentLangGraph(agentName: string): Promise<LangGraphGraphInfo[]> {
    return this.request<LangGraphGraphInfo[]>(
      `/api/v1/agents/${encodeURIComponent(agentName)}/langgraph`,
    );
  }

  async reloadAgents(): Promise<AgentReloadResult> {
    return this.request<AgentReloadResult>('/api/v1/agents/reload', { method: 'POST' });
  }

  // Admin-only: a caller without the admin role gets the 404 an unmounted path answers.
  async getAgentLoadErrors(): Promise<AgentLoadErrorsResponse> {
    return this.request<AgentLoadErrorsResponse>('/api/v1/agents/load-errors');
  }

  async executeAgent(
    agentName: string,
    opts: ExecuteAgentOptions,
  ): Promise<AgentExecutionResponse> {
    const endpoint = agentExecutionPath(agentName, opts.queryParams);
    const hasBody = !!(opts.body && Object.keys(opts.body).length > 0);
    return this.request<AgentExecutionResponse>(endpoint, {
      method: 'POST',
      headers: {
        ...(opts.headers ?? {}),
        ...(hasBody ? { 'Content-Type': 'application/json' } : {}),
      },
      body: hasBody ? JSON.stringify(opts.body) : undefined,
    });
  }

  async killProcess(id: number): Promise<ProcessStatusResponse> {
    return this.request<ProcessStatusResponse>(`/api/v1/kill/${id}`, {
      method: 'DELETE',
    });
  }

  async retryProcess(id: number): Promise<AgentExecutionResponse> {
    return this.request<AgentExecutionResponse>(
      `/api/v1/processes/${id}/retry`,
      { method: 'POST' },
    );
  }

  /** Fire an agent as its cron would (source `cron`, owner `system:cron`, no inputs). */
  async fireAgentCron(agentName: string): Promise<void> {
    await this.request<void>(
      `/api/v1/agents/${encodeURIComponent(agentName)}/cron-run`,
      { method: 'POST' },
    );
  }

  async getProcessLangGraph(
    id: number,
    opts?: { graph?: boolean },
  ): Promise<LangGraphRunStatus> {
    const qs = opts?.graph ? '?graph=true' : '';
    return this.request<LangGraphRunStatus>(`/api/v1/processes/${id}/langgraph${qs}`);
  }

  async resumeProcess(id: number): Promise<AgentExecutionResponse> {
    return this.request<AgentExecutionResponse>(
      `/api/v1/processes/${id}/resume`,
      { method: 'POST' },
    );
  }

  async getQuestions(filters?: {
    status?: QuestionStatus;
    processId?: number;
  }): Promise<QuestionsListResponse> {
    const params = new URLSearchParams();
    if (filters?.status) params.set('status', filters.status);
    if (filters?.processId !== undefined) params.set('processId', String(filters.processId));
    const qs = params.toString();
    return this.request<QuestionsListResponse>(`/api/v1/questions${qs ? `?${qs}` : ''}`);
  }

  async answerQuestion(id: string, answer: string): Promise<Question> {
    return this.request<Question>(
      `/api/v1/questions/${encodeURIComponent(id)}/answer`,
      {
        method: 'POST',
        body: JSON.stringify({ answer } satisfies AnswerQuestionRequest),
      },
    );
  }

  async getRunMessages(processId: number): Promise<RunMessagesListResponse> {
    return this.request<RunMessagesListResponse>(`/api/v1/status/${processId}/messages`);
  }

  async sendRunMessage(processId: number, text: string): Promise<RunMessage> {
    const body: SendRunMessageRequest = { text };
    return this.request<RunMessage>(`/api/v1/status/${processId}/messages`, {
      method: 'POST',
      body: JSON.stringify(body),
    });
  }

  async cancelDispatch(id: number): Promise<void> {
    await this.request<void>(`/api/v1/dispatches/${id}`, { method: 'DELETE' });
  }

  async getContinuations(filters?: {
    status?: ContinuationStatus;
    agentName?: string;
  }): Promise<ContinuationsListResponse> {
    const params = new URLSearchParams();
    if (filters?.status) params.set('status', filters.status);
    if (filters?.agentName) params.set('agentName', filters.agentName);
    const qs = params.toString();
    return this.request<ContinuationsListResponse>(
      `/api/v1/continuations${qs ? `?${qs}` : ''}`,
    );
  }

  async cancelContinuation(id: number): Promise<void> {
    await this.request<void>(`/api/v1/continuations/${id}`, { method: 'DELETE' });
  }

  async getHeartbeat(): Promise<HeartbeatResponse> {
    return this.request<HeartbeatResponse>('/api/v1/heartbeat');
  }

  async getHealth(): Promise<HealthResponse> {
    return this.request<HealthResponse>('/api/v1/health');
  }

  async getCosts(): Promise<CostsResponse> {
    return this.request<CostsResponse>('/api/v1/costs');
  }

  async getMonthlyCosts(month?: string): Promise<MonthlyCostsResponse> {
    const qs = month ? `?${new URLSearchParams({ month }).toString()}` : '';
    return this.request<MonthlyCostsResponse>(`/api/v1/costs/monthly${qs}`);
  }

  async getTotalCosts(): Promise<TotalCostsResponse> {
    return this.request<TotalCostsResponse>('/api/v1/costs/totals');
  }

  async getCostsByTag(key: string): Promise<CostByTagResponse> {
    return this.request<CostByTagResponse>(`/api/v1/costs/by-tag/${encodeURIComponent(key)}`);
  }

  async getRunners(): Promise<RunnersStatusResponse> {
    return this.request<RunnersStatusResponse>('/api/v1/runners');
  }

  async getRunnerQueue(): Promise<RunnerQueueStatusResponse> {
    return this.request<RunnerQueueStatusResponse>('/api/v1/runners/queue');
  }

  async listArtifacts(processId: number): Promise<ArtifactListing> {
    const params = new URLSearchParams({ processId: String(processId) });
    return this.request<ArtifactListing>(`/api/v1/artifacts/list?${params.toString()}`);
  }

  async downloadArtifact(processId: number, artifactPath: string): Promise<ArtifactDownload> {
    const params = new URLSearchParams({
      processId: String(processId),
      path: artifactPath,
    });

    const { blob, headers } = await this.requestBlob(
      `/api/v1/artifacts?${params.toString()}`
    );

    return {
      blob,
      filename: extractFilename(artifactPath),
      isComplete: headers.get('X-File-Complete') === 'true',
      processStatus: headers.get('X-Process-Status') || 'UNKNOWN',
    };
  }

  async listAgentFiles(agentName: string): Promise<AgentFileListResponse> {
    return this.request<AgentFileListResponse>(
      `/api/v1/agents/${encodeURIComponent(agentName)}/files`,
    );
  }

  async readAgentFile(agentName: string, path: string): Promise<AgentFileContentResponse> {
    return this.request<AgentFileContentResponse>(
      agentFilePath(agentName, path),
    );
  }

  async writeAgentFile(
    agentName: string,
    path: string,
    content: string,
  ): Promise<AgentFileWriteResponse> {
    return this.request<AgentFileWriteResponse>(
      agentFilePath(agentName, path),
      {
        method: 'PUT',
        body: JSON.stringify({ content } satisfies AgentFileWriteRequest),
      },
    );
  }

  async deleteAgentFile(agentName: string, path: string): Promise<void> {
    await this.request<void>(
      agentFilePath(agentName, path),
      { method: 'DELETE' },
    );
  }

  async createAgent(name: string): Promise<CreateAgentResponse> {
    return this.request<CreateAgentResponse>('/api/v1/agents', {
      method: 'POST',
      body: JSON.stringify({ name } satisfies CreateAgentRequest),
    });
  }

  async debugAgentCommand(
    agentName: string,
    req: DebugAgentRequest,
  ): Promise<AgentExecutionResponse> {
    return this.request<AgentExecutionResponse>(
      `/api/v1/agents/${encodeURIComponent(agentName)}/debug`,
      {
        method: 'POST',
        body: JSON.stringify(req),
      },
    );
  }

  async getAgentSchema(): Promise<unknown> {
    return this.request<unknown>('/api/v1/schemas/agent');
  }

  async login(username: string, password: string): Promise<LoginResponse> {
    return this.request<LoginResponse>('/api/v1/auth/login', {
      method: 'POST',
      body: JSON.stringify({ username, password } satisfies LoginRequest),
    });
  }

  async logout(): Promise<void> {
    await this.request<void>('/api/v1/auth/logout', { method: 'POST' });
  }

  async getAuthMe(): Promise<MeResponse> {
    return this.request<MeResponse>('/api/v1/auth/me');
  }

  async fetchArtifactContent(processId: number, artifactPath: string): Promise<ArtifactContent> {
    const params = new URLSearchParams({ processId: String(processId), path: artifactPath });
    const url = `${this.baseUrl}/api/v1/artifacts?${params.toString()}`;
    const headers = { [CSRF_HEADER]: '1', ...this.authorizationHeader() };

    const controller = new AbortController();
    // The client timeout bounds the response headers; the view's own timeout then
    // bounds the body read, which `send` leaves unbounded (ADR-0047 rule 5).
    let timeoutId = setTimeout(() => controller.abort(), this.timeout);
    let responded = false;
    try {
      const response = await fetch(url, { headers, credentials: this.credentials(), signal: controller.signal });
      responded = true;
      clearTimeout(timeoutId);
      timeoutId = setTimeout(() => controller.abort(), ARTIFACT_VIEW_TIMEOUT_MS);

      if (!response.ok) await failOnError(response, '/api/v1/artifacts');

      const { content, truncated } = await readCappedBody(response, MAX_ARTIFACT_VIEW_BYTES);
      return {
        content,
        truncated,
        filename: extractFilename(artifactPath),
        isComplete: response.headers.get('X-File-Complete') === 'true',
        processStatus: response.headers.get('X-Process-Status') || 'UNKNOWN',
      };
    } catch (error) {
      // The timeout and cap errors state the limit only, never the body (ADR-0047 rule 7).
      throw toHomerApiError(error, responded);
    } finally {
      clearTimeout(timeoutId);
    }
  }
}

/** Wraps a non-HTTP failure; [responded] = the fetch resolved, so `read` threw. */
function toHomerApiError(error: unknown, responded: boolean): HomerApiError {
  if (error instanceof HomerApiError) return error;
  const timedOut = error instanceof Error && error.name === 'AbortError';
  const wrapped = new HomerApiError(
    timedOut ? 'Request timeout' : error instanceof Error ? error.message : 'Unknown error occurred',
  );
  wrapped.failure = timedOut ? 'timeout' : responded ? 'invalid-response' : 'unreachable';
  return wrapped;
}

/** One agent file's endpoint; each `path` segment is encoded, its `/`s kept. */
function agentFilePath(agentName: string, path: string): string {
  const encoded = path
    .split('/')
    .map((s) => encodeURIComponent(s))
    .join('/');
  return `/api/v1/agents/${encodeURIComponent(agentName)}/files/${encoded}`;
}

export const homerApi = new HomerApiClient();
export { HomerApiError };
export {
  AUTH_METHODS_TIMEOUT_MS,
  MAX_AUTH_METHODS_BYTES,
  MAX_OIDC_LABEL_CHARS,
  getAuthMethods,
} from '@/lib/api/auth-methods';
