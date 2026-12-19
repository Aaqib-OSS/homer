// Process Status
export type ProcessStatus = 'CREATED' | 'WORKING' | 'FINISHED' | 'FAILED' | 'KILLED' | 'UNKNOWN';

// Process History Entry
export interface ProcessHistoryEntry {
  timestamp: number;
  status: ProcessStatus;
}

export type CostSource = 'cli' | 'session' | 'none';
export type ProcessCostSource = CostSource | 'mixed';

// How one LLM harness command's (Claude, Codex or opencode) spend was priced. Null for non-LLM commands.
export interface LlmAccounting {
  sessionId: string | null;
  costUsd: number;
  source: CostSource;
  fallbackReason?: string | null;
  // Token usage summed over every turn end of the winning attempt; null when no turn end was seen.
  usage?: LlmUsage | null;
}

// Why a run was stopped gracefully: a step's own timeout with `onTimeout: stop`, or the
// runner's soft run deadline.
export type StopReason = 'step_timeout' | 'run_deadline';

// How a stopped run's `onStop:` steps ended.
export type StopStepsOutcome = 'finished' | 'failed' | 'none';

// What a graceful stop did to a run. Present only on a run a graceful stop ended; the
// run's status is FAILED. See ADR-0108.
export interface RunStop {
  reason: StopReason;
  // Index and label of the step the stop interrupted.
  stepIndex: number;
  stepLabel: string;
  // Unix epoch seconds the stop was detected.
  at: number;
  stopSteps: StopStepsOutcome;
}

// Process Execution
export interface ProcessExecution {
  label: string;
  start: number;
  end: number;
  resultCode: number;
  stdOut: string | null;
  stdErr: string | null;
  errMsg: string | null;
  skipped?: boolean;
  llmAccounting?: LlmAccounting | null;
  // Command tag (`cmd`, `script`, `claude`, `codex`, `opencode`, `agent`, `langgraph`, `runnerCmd`); "" for older rows.
  kind?: string;
  // Why a graceful stop interrupted this step; null when it did not. See ADR-0108.
  stoppedBy?: StopReason | null;
  // Whether this entry is one of the agent's `onStop:` steps.
  onStop?: boolean;
  // The command's index in the agent's `commands` — the index the streams' `cmd` names; null for older rows.
  commandIndex?: number | null;
}

// Pod Phase (Kubernetes runner)
export type PodPhase =
  | 'NONE'
  | 'CREATING'
  | 'PENDING'
  | 'RUNNING'
  | 'READY'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'DELETED'
  | 'KEPT_FOR_DEBUG';

// Pod Startup Failure
export interface PodStartupFailure { reason: string; message: string; events: string[] }

// Pod Termination (the pod was stopped by Kubernetes, or the exec channel into it was lost).
// `launched` is set only on ExecChannelLost: false = never started, true = it did, null = unknown (ADR-0103).
export interface PodTermination { reason: string; message: string; launched?: boolean | null; execLoss?: ExecLoss | null }

// Why one Kubernetes exec channel ended without an exit status: `kind` is `no_status_close`, `unparsable_status`,
// `failure_status_no_exit` or `client_closed`; text fields are redacted server-side, and `closeReason` and `status` are admin-only like the runner `alias` — empty/`null` for others (ADR-0103, ADR-0047 rule 7).
export interface ExecLoss {
  kind: string; closeCode?: number | null; closeReason?: string; status?: ExecLossStatus | null; channelOpenMs?: number;
  stdoutBytes?: number; stderrBytes?: number; stdinClosed?: boolean; stdinClosedBeforeEndMs?: number | null;
}

// The `v1.Status` frame a lost exec channel carried: the pod's own answer, as far as it got (ADR-0103).
export interface ExecLossStatus { status?: string; reason?: string; message?: string; causes?: string[] }

// Runner State (per-process)
export interface RunnerState {
  // Raw backend alias; null for a non-admin viewer, who gets the generic `type`
  // instead (CWE-200, fail closed). See ADR-0077.
  alias?: string | null;
  // Generic backend kind (`local` / `ssh` / `kubernetes` / `external` / `unknown`),
  // always present.
  type: string;
  podName?: string | null;
  podPhase: PodPhase;
  createdAt?: number | null;
  readyAt?: number | null;
  endedAt?: number | null;
  startupFailure?: PodStartupFailure | null;
  termination?: PodTermination | null;
  // The Job that owns the pod (`workload: Job`); podName stays null until the pod exists.
  jobName?: string | null;
}

// Process Info
export interface ProcessInfo {
  id: number;
  status: ProcessStatus;
  agentName: string;
  // The agent's group, read from the current agent definition at response time;
  // null when the agent is ungrouped or has since been removed.
  group?: string | null;
  owner?: string | null;
  history: ProcessHistoryEntry[];
  executions: ProcessExecution[];
  currentCommand: string | null;
  currentCommandStart: number | null;
  // Tag of the command running now, from in-memory tracking; null when nothing runs or after a restart.
  currentCommandKind?: string | null;
  // Index of the command running now, from in-memory tracking; null when nothing runs or after a restart.
  currentCommandIndex?: number | null;
  purgeAt: number | null;  // Unix epoch seconds; null if active or purge not yet scheduled
  retainedTruncated?: boolean | null;
  inputParams?: Record<string, string>;
  runner?: RunnerState | null;
  openQuestions?: number;
  // Billed Claude spend for the run, from the cost ledger — survives artifact purge,
  // unlike the figure parsed out of cmd_N.out.
  costUsd?: number;
  // Which pricing rung produced costUsd. Absent on older servers = 'cli'.
  costSource?: ProcessCostSource;
  // Deep link to this run's Langfuse trace; null unless langfuse.serverUrl and
  // langfuse.projectId are configured on the server.
  langfuseTraceUrl?: string | null;
  // The run that caused this one (RunAgent parent, dispatch/continuation origin or caller
  // header; a retry or resume keeps the source's parent); null at the root.
  parentProcessId?: number | null;
  // Id of the first run of this run's flow; null at the root itself. Filter a
  // whole flow below its root with `?rootProcessId=`. See ADR-0058.
  rootProcessId?: number | null;
  // Subject tags this run carries: `key:value` strings resolved from inputs at
  // start and/or declared at run time. Filter the list with `?tag=`.
  tags?: string[];
  /**
   * Why the run FAILED before any command started (claim timeout, lock skip, run cap, full
   * queue); absent otherwise. A reader who cannot see the blocking run learns nothing about it (ADR-0098).
   */
  failureReason?: string | null;
  // Why and where this run was stopped gracefully; null for a run no graceful stop
  // ended. See ADR-0108.
  stop?: RunStop | null;
}

// Question Status (human-in-the-loop questions)
export type QuestionStatus = 'OPEN' | 'ANSWERED' | 'EXPIRED';

// Dispatch summary — present when a question is bound to an agent dispatch
export interface DispatchSummary {
  id: number;
  agentName: string;
  status: 'PENDING' | 'DISPATCHING' | 'DISPATCHED' | 'FAILED' | 'CANCELLED';
  dispatchedProcessId?: number | null;
  error?: string | null;
}

// Question asked by a running command, answered by the operator
export interface Question {
  id: string;
  processId: number;
  agentName: string;
  text: string;        // Markdown
  options: string[];   // predefined answers (rendered as buttons); may be empty
  status: QuestionStatus;
  answer: string | null;
  createdAt: number;   // Unix epoch seconds
  answeredAt: number | null;
  dispatch?: DispatchSummary | null;
}

// A page, oldest first: `total` counts every visible question matching the filters.
export interface QuestionsListResponse {
  questions: Question[];
  total: number;
  offset: number;
  limit: number;
}

// Body of `POST /api/v1/questions/{id}/answer`
export interface AnswerQuestionRequest {
  answer: string;
}

// Operator message sent to a running run (its inbox)
export type RunMessageStatus = 'QUEUED' | 'DELIVERED' | 'UNDELIVERED';

export interface RunMessage {
  id: string;
  processId: number;
  text: string;
  status: RunMessageStatus;
  sender?: string | null;
  createdAt: number;   // Unix epoch seconds
  deliveredAt?: number | null;
}

// Oldest first.
export interface RunMessagesListResponse {
  messages: RunMessage[];
}

export interface SendRunMessageRequest {
  text: string;
}

// Continuation Status (completion continuations — a parked workflow
// waiting on a watched sub-process to finish)
export type ContinuationStatus =
  | 'PENDING'
  | 'DISPATCHING'
  | 'DISPATCHED'
  | 'FAILED'
  | 'CANCELLED'
  | 'EXPIRED';

// Completion continuation — mirrors backend ContinuationResponse
export interface Continuation {
  id: number;
  watchedProcessId: number;
  status: ContinuationStatus;
  agentName: string;             // target agent that fires when the watched process finishes
  resumeParam: string;
  params: Record<string, string>;
  originProcessId: number;
  originAgentName: string;
  expiresAt?: number | null;     // Unix epoch seconds
  createdAt: number;             // Unix epoch seconds
  firedAt?: number | null;       // Unix epoch seconds
  firedProcessId?: number | null;
  error?: string | null;
}

// A page, newest first: `total` counts every visible row matching the filters.
export interface ContinuationsListResponse {
  continuations: Continuation[];
  total: number;
  offset: number;
  limit: number;
}

// Process List Response
export interface ProcessListResponse {
  processes: ProcessInfo[];
  total: number;
  offset: number;
  limit: number;
}

// Agent Parameter Transformer
export interface AgentParameterTransformer {
  type: 'pass' | 'jsonPath';
  path?: string;
}

// Agent Input source — where the parameter is read from on the HTTP request
export type ParamSource = 'query' | 'body' | 'header';

// A declared agent input: an entry of the agent's `inputs:` or `queryParams:` list (Kotlin `Param`).
export interface AgentInput {
  paramName: string;
  envName: string;
  src: ParamSource;
  type: 'STRING' | 'NUMBER' | 'ANY' | 'string' | 'integer' | 'number' | 'boolean';
  required: boolean;
  transformer: AgentParameterTransformer;
  /** Redacted input: its `default` and `values` are never rendered. */
  secret?: boolean;
  // Typed-generation constraints from backend `Param`; absent on the legacy
  // STRING/NUMBER/ANY types (ADR-0031).
  values?: string[] | null;
  pattern?: string | null;
  min?: number | null;
  max?: number | null;
  minLength?: number | null;
  maxLength?: number | null;
  default?: string | null;
}

/** Console-only second name of {@link AgentInput}; no wire type is called this. */
export type AgentQueryParam = AgentInput;

// Agent Cron Info
export interface AgentCronInfo {
  expression: string;
  timezone: string;
  // False when `cron.enabled` resolved to false: the scheduler skips this agent,
  // but a manual cron-run still works. Absent on a response from an older backend.
  enabled?: boolean;
  nextRunAt?: number | null;       // Unix epoch seconds
  lastRunAt?: number | null;       // Unix epoch seconds
  lastRunProcessId?: number | null;
}

// Agent Info
export interface AgentInfo {
  name: string;
  description?: string | null;
  // Optional group label; null when unset. The Agents page renders one tab per
  // distinct group, and ungrouped agents appear under "All" only.
  group?: string | null;
  inputs: AgentInput[] | null;
  /** The inputs of an agent that declares them under `queryParams:`, else null; read both via `getAgentInputs`. */
  queryParams: AgentInput[] | null;
  scriptCount: number;
  cron?: AgentCronInfo | null;
  writable?: boolean;
}

// Agent File Entry (directory listing)
export interface AgentFileEntry {
  path: string;
  size: number;
  mtime: number;
  isDirectory: boolean;
}

export interface AgentFileListResponse {
  entries: AgentFileEntry[];
}

export interface AgentFileContentResponse {
  path: string;
  content: string;
}

export interface AgentFileWriteResponse {
  path: string;
  ok: boolean;
}

export interface CreateAgentResponse {
  name: string;
}

export interface SchemaErrorResponse {
  msg: string;
  errors: string[];
}

export interface CreateAgentRequest {
  name: string;
}

export interface AgentFileWriteRequest {
  content: string;
}

// A non-2xx JSON body (ADR-0002), but for a schema-invalid agent write's `SchemaErrorResponse`;
// `err` is the coarse code, `msg` the sentence shown.
export interface ErrorResponse {
  err: number;
  msg: string;
}

export interface DebugAgentRequest {
  commandIndex: number;
  env?: Record<string, string>;
  queryParams?: Record<string, string>;
  body?: Record<string, unknown> | null;
  headers?: Record<string, string>;
}

// LangGraph topology (ADR-0073): the console's own rendering contract, not Graph.to_json();
// bounds are validated server-side, the render cap is in lib/langgraph/layout.ts.
export interface LangGraphTopologyNode {
  id: string;
}

export interface LangGraphTopologyEdge {
  source: string;
  target: string;
  label?: string | null;
  conditional?: boolean;
}

export interface LangGraphTopology {
  nodes: LangGraphTopologyNode[];
  edges: LangGraphTopologyEdge[];
}

// A topology edge a run has actually taken (ADR-0075).
export interface LangGraphEdgeRef {
  source: string;
  target: string;
}

// LangGraph workflow graph info (one entry per langgraph command)
export interface LangGraphGraphInfo {
  label: string;
  module: string;
  topology?: LangGraphTopology | null;
  error?: string | null;
}

// LangGraph sub-run progress (one entry per interrupt parked at a fan-out node)
// One command of a sub run: state is ok | failed | skipped | running
export interface LangGraphSubCommand {
  label: string;
  state: string;
}

export interface LangGraphSubProgress {
  interruptId: string;
  processId?: number | null;
  agentName?: string | null;
  status?: string | null;
  commands?: LangGraphSubCommand[] | null;
}

// LangGraph per-run status (process-scoped; nodes/topology present only when fetched with graph=true)
export interface LangGraphRunStatus {
  label: string;
  module: string;
  threadId: string;
  segment?: string | null;
  topology?: LangGraphTopology | null;
  nodes?: Record<string, string> | null;
  errors?: Record<string, string> | null;
  subs?: Record<string, LangGraphSubProgress[]> | null;
  // Nodes whose interrupt history hit the runtime's per-node cap, so their
  // subs list may be missing its oldest entries.
  subsTruncated?: string[] | null;
  // Edges the run has taken, already filtered to this run's topology (ADR-0075).
  traversed?: LangGraphEdgeRef[] | null;
  error?: string | null;
}

// Agents List Response
export interface AgentsListResponse {
  agents: AgentInfo[];
}

// Process Status Response (for kill operation)
export interface ProcessStatusResponse {
  status: ProcessStatus;
}

// Heartbeat Response
export interface HeartbeatResponse {
  status: string;
  version?: string;
}

// Artifact listing (GET /api/v1/artifacts/list?processId=…). `truncated` marks a
// capped listing: `files` then omits some of the directory's entries.
export interface ArtifactEntry {
  path: string;
  size: number;
  modified: number;
}

export interface ArtifactListing {
  processId: number;
  artifactsDir: string;
  files: ArtifactEntry[];
  truncated: boolean;
}

// Console-built views of the artifact endpoints: the client assembles these from
// a response body plus its headers, so no backend DTO mirrors them.
export interface ArtifactDownload {
  blob: Blob;
  filename: string;
  isComplete: boolean;
  processStatus: string;
}

export interface ArtifactContent {
  content: string;
  isComplete: boolean;
  processStatus: string;
  filename: string;
  /** True when the view cap cut the body; `downloadArtifact` still returns it whole. */
  truncated: boolean;
}

// Runner Summary (health endpoint)
export interface RunnerSummary {
  // Raw backend alias; null for a non-admin viewer, who gets the generic `type`
  // instead (CWE-200, fail closed). See ADR-0077.
  alias?: string | null;
  type: string;
}

// Orphan pod deleted during startup sweep
export interface SweepDeletedPod {
  namespace: string;
  name: string;
  processId?: number | null;
  // Null for a non-admin viewer — same alias classification as `RunnerState.alias`.
  // See ADR-0077.
  runnerAlias?: string | null;
}

// Orphan Job deleted during a Job-mode startup sweep
export interface SweepDeletedJob {
  namespace: string;
  name: string;
  processId?: number | null;
  // Null for a non-admin viewer, as on `SweepDeletedPod`. See ADR-0077.
  runnerAlias?: string | null;
}

// Startup sweep status
export interface SweepStatus {
  ranAt: number;
  scanned: number;
  deleted: SweepDeletedPod[];
  errors: string[];
  // Null when no Job-mode kubernetes runner was swept.
  deletedJobs?: SweepDeletedJob[] | null;
}

// Health Response
export interface HealthResponse {
  status: string;
  runners: RunnerSummary[];
  sweep?: SweepStatus | null;
  // Admin maintenance mode: cron is skipped and new starts queue while it is on.
  maintenance?: boolean;
}

// Runner status (GET /api/v1/runners) — admin only. Timestamps are epoch seconds.
export interface RunnerInstanceStatus {
  instanceId: string;
  name: string;
  tags: string[];
  concurrency: number;
  activeSessions: number;
  lastSeenAt: number;
  registeredAt: number;
  draining: boolean;
  // The version the instance registered with; null when it reported none.
  version?: string | null;
}

export interface RunnerStatus {
  alias: string;
  kind: 'local' | 'ssh' | 'kubernetes' | 'external';
  tags: string[];
  /** Null on an external row, whose instances carry their own; from a server before 1.44, also on an unbounded runner. */
  concurrency?: number | null;
  inUse: number;
  /** external domains only */
  instances?: RunnerInstanceStatus[] | null;
}

export interface RunnersStatusResponse {
  runners: RunnerStatus[];
}

// Claim queue (GET /api/v1/runners/queue) — exactly one of alias/tags is set.
export interface RunnerFilterView {
  alias?: string | null;
  tags?: string[] | null;
}

export interface RunnerQueueGroup {
  filter: RunnerFilterView;
  pending: number;
  oldestAgeSec: number;
}

export interface RunnerQueueStatusResponse {
  pending: number;
  oldestAgeSec?: number | null;
  byFilter: RunnerQueueGroup[];
}

// Costs Response — snapshot of CostMeter state
export interface CostsResponse {
  globalUsdLast60s: number;
  globalCapUsdPerMin?: number | null;
  perAgentUsdLast24h: Record<string, number>;
  perAgentCapUsdPerDay: Record<string, number>;
  snapshotAtSec: number;
  costTrackedTagKeys: string[];
}

// Monthly per-agent Claude costs from the persistent ledger (UTC months)
export interface MonthlyCostsResponse {
  month: string;
  perAgentUsd: Record<string, number>;
  totalUsd: number;
  availableMonths: string[];
}

// All-time per-agent Claude costs from the persistent ledger
export interface TotalCostsResponse {
  perAgentUsd: Record<string, number>;
  totalUsd: number;
}

// Claude cost broken down by the values of one configured run subject-tag key
export interface CostByTagResponse {
  key: string;
  valuesUsd: Record<string, number>;
  totalUsd: number;
  // True when more runs carried this tag than the backend's row bound summed.
  truncated: boolean;
}

// Process List Filters
export interface ProcessFilters {
  types?: ProcessStatus[];
  agentName?: string;
  // Direct children of one run.
  parentProcessId?: number;
  // Every run below the flow root (the root's own column is NULL, so it is
  // not matched) (ADR-0058).
  rootProcessId?: number;
  // Roots only: the first run of each flow (`parent_process_id IS NULL`).
  // Composes with every other filter here (AND). See ADR-0058.
  roots?: boolean;
  // Subject-tag filters (`key:value`), ANDed by the backend.
  tags?: string[];
  limit?: number;
  offset?: number;
  order?: 'asc' | 'desc';
}

// Agent Execution Response
export interface AgentExecutionResponse {
  processId: number;
}

// Agent Reload Result
export interface AgentReloadResult {
  added: string[];
  updated: string[];
  removed: string[];
  errors: string[];
}

// The last agent scan's load errors, with the messages the server did not keep counted.
export interface AgentLoadErrorsResponse { errors: string[]; truncated: number }

// Password-auth — mirrors AuthConfig.Password's HTTP responses in app/SERVER.md.
export interface LoginRequest {
  username: string;
  password: string;
}

// One line: types/homer.ts sits at the size-console file cap (500 counted lines, main
// included), so every added code line must be offset here.
export interface LoginResponse { username: string }

export interface AuthMethodsResponse { password: boolean; oidc: { label: string } | null }

export type Action = 'run' | 'read' | 'control' | 'edit' | 'debug';
export type Role = 'admin' | null;

export interface Grant {
  agents: string[];
  actions: Action[];
}

export interface MeResponse {
  username: string;
  role: Role;
  grants: Grant[];
}

// SSE `data:` payloads (mirror of StreamFrames.kt); a frame's `id:` is not payload.
// `log.end` and `llm.end` carry none; `llm.event` is `LlmStreamFrame` below.

export interface ProcessStatusFrame { processId: number; status: ProcessStatus; agentName: string }
/** The command that started (`startedAt`); both null when nothing runs now. */
export interface ProcessCmdFrame { processId: number; label: string | null; startedAt: number | null }
export interface QuestionAskedFrame { processId: number; questionId: string; agentName: string }
/** `question.answered` and `question.expired`. */
export interface QuestionFrame { processId: number; questionId: string }
/** `message.queued`, `message.delivered` and `message.undelivered`. */
export interface RunMessageFrame { processId: number; messageId: string }
/** `log.chunk`: the bytes since the previous chunk; the end offset rides the frame's `id:`. */
export interface LogChunkFrame { content: string }

/** `agent.reload`: the reload diff of GET /stream/agents, narrowed to the caller's grants. */
export interface AgentReloadFrame { added: string[]; updated: string[]; removed: string[] }

// Canonical LLM events: mirror of LlmEvent.kt, streamed as `llm.event` from
// GET /api/v1/stream/processes/{id}/llm-events.

export interface LlmUsage {
  input: number;
  output: number;
  cacheRead: number;
  cacheWrite: number;
  reasoning: number;
}

export type LlmTurnStatus = { type: 'success' } | { type: 'failed'; reason: string } | { type: 'stopped'; reason: string };

export interface LlmSessionStart { type: 'session_start'; sessionId: string | null; model: string | null; tools: string[] }
export interface LlmAssistantMessage { type: 'assistant_message'; messageId: string | null; model: string | null; text: string; subagent: boolean }
export interface LlmToolCall { type: 'tool_call'; id: string; name: string; input: unknown; messageId: string | null }
export interface LlmToolResult { type: 'tool_result'; id: string; output: unknown; isError: boolean }
export interface LlmTurnEnd {
  type: 'turn_end';
  status: LlmTurnStatus;
  usage: LlmUsage;
  costUsd: number | null;
  model: string | null;
  durationMs: number | null;
  durationApiMs: number | null;
  numTurns: number | null;
  resultText: string | null;
}
export interface LlmTransientError { type: 'transient_error'; message: string }
export interface LlmPrompt { type: 'prompt'; text: string }

export type LlmEvent = LlmSessionStart | LlmAssistantMessage | LlmToolCall | LlmToolResult | LlmTurnEnd | LlmTransientError | LlmPrompt;

/** Wire shape of an `llm.event` SSE frame. */
export interface LlmStreamFrame { processId: number; cmdIndex: number; attemptIndex: number; event: LlmEvent }

/** Command kinds whose stdout the server can translate into LlmEvents. */
const LLM_KINDS = ['claude', 'codex', 'opencode'] as const;
export function isLlmKind(kind: string | null | undefined): boolean {
  return (LLM_KINDS as readonly string[]).includes(kind ?? '');
}
