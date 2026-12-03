import type {
  AgentInfo,
  AgentsListResponse,
  HealthResponse,
  MeResponse,
  ProcessExecution,
  ProcessInfo,
  ProcessListResponse,
  Question,
  QuestionsListResponse,
  RunMessage,
  RunMessagesListResponse,
} from '@/types/homer';

const START = 1_700_000_000;

/** A finished run as `GET /api/v1/status/{id}` sends it; each fixture here takes overrides for what a test is about. */
export function processInfo(overrides: Partial<ProcessInfo> = {}): ProcessInfo {
  return {
    id: 1,
    status: 'FINISHED',
    agentName: 'demo',
    group: null,
    owner: null,
    history: [
      { timestamp: START, status: 'WORKING' },
      { timestamp: START + 10, status: 'FINISHED' },
    ],
    executions: [],
    currentCommand: null,
    currentCommandStart: null,
    purgeAt: null,
    parentProcessId: null,
    rootProcessId: null,
    tags: [],
    ...overrides,
  };
}

export function execution(overrides: Partial<ProcessExecution> = {}): ProcessExecution {
  return {
    label: 'build',
    start: START,
    end: START + 10,
    resultCode: 0,
    stdOut: null,
    stdErr: null,
    errMsg: null,
    kind: 'cmd',
    ...overrides,
  };
}

export function processList(processes: ProcessInfo[], page: Partial<ProcessListResponse> = {}): ProcessListResponse {
  return { processes, total: processes.length, offset: 0, limit: 50, ...page };
}

export function agentInfo(overrides: Partial<AgentInfo> = {}): AgentInfo {
  return {
    name: 'demo',
    description: null,
    group: null,
    inputs: null,
    queryParams: null,
    scriptCount: 1,
    cron: null,
    writable: false,
    ...overrides,
  };
}

export function agentsList(agents: AgentInfo[]): AgentsListResponse {
  return { agents };
}

export function admin(overrides: Partial<MeResponse> = {}): MeResponse {
  return { username: 'alice', role: 'admin', grants: [], ...overrides };
}

export function health(overrides: Partial<HealthResponse> = {}): HealthResponse {
  return { status: 'ok', runners: [], sweep: null, maintenance: false, ...overrides };
}

export function questionsList(questions: Question[]): QuestionsListResponse {
  return { questions, total: questions.length, offset: 0, limit: 50 };
}

export function runMessages(messages: RunMessage[]): RunMessagesListResponse {
  return { messages };
}
