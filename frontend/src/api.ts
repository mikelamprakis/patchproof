// Thin client for the PatchProof API. Session cookie auth; state-changing calls echo the XSRF-TOKEN cookie.

export type DependencyPath = { project: string; module: string; scope: string; direct: boolean; path: string[] };

export type Finding = {
  id: number;
  repositoryId: number;
  repository: string;
  advisoryId: string;
  ecosystem: string;
  packageName: string;
  version: string;
  status: "OPEN" | "RESOLVED";
  origin: "ONBOARDING" | "NEW_ADVISORY" | "INTRODUCED_BY_CHANGE";
  fixedVersions: string[];
  firstSeenAt: string;
  firstSeenScanId: number;
  lastSeenAt: string;
  resolvedAt: string | null;
  firstSeenCommit: string;
  lastSeenCommit: string;
  summary: string | null;
  published: string | null;
  severity: string | null;
  advisoryUrl: string;
  aliases: string[] | null;
  paths: DependencyPath[] | null;
};

export type FindingEvent = { id: number; scanRunId: number | null; type: string; detail: Record<string, unknown>; at: string };
export type AdvisoryRecord = {
  id: string;
  summary: string | null;
  details: string | null;
  published: string | null;
  modified: string;
  withdrawn: string | null;
  references: { type: string; url: string }[] | null;
};
export type FindingDetail = Finding & { events: FindingEvent[]; advisories: AdvisoryRecord[] };

export type Repository = {
  id: number;
  fullName: string;
  defaultBranch: string;
  enabled: boolean;
  cloneUrl: string | null;
  buildCommand: string | null;
  snapshotId: number | null;
  ecosystem: Ecosystem | null;
  commitSha: string | null;
  ref: string | null;
  importedAt: string | null;
  moduleCount: number | null;
  packageCount: number | null;
  openFindings: number;
  fixableFindings: number;
  lastScanStatus: string | null;
  lastScannedAt: string | null;
  lastScanId: number | null;
  source: "MANUAL" | "GITHUB_APP";
  removedAt: string | null;
  inventoryStatus: "QUEUED" | "RESOLVING" | "OK" | "PARTIAL" | "FAILED" | "UNSUPPORTED" | null;
  inventoryNote: string | null;
  inventoryCheckedAt: string | null;
  projectDir: string | null;
  projects: RepositoryProject[] | null;
  aiRepair: boolean;
};

/** One project inside a repository. dir is "" for the root. */
export type RepositoryProject = {
  dir: string;
  ecosystem: Ecosystem;
  enabled: boolean;
  buildCommand: string | null;
  status: "OK" | "FAILED" | null;
  note: string | null;
  packages: number;
};

export type Ecosystem = "Maven" | "npm" | "PyPI";

export type RepairStatus = {
  available: boolean;
  provider: string | null;
  maxAttempts: number;
  timeLimitMinutes: number;
  maxChangedLines: number;
};

export type GitHubInstallation = {
  id: number;
  accountLogin: string;
  accountType: string;
  repositorySelection: string;
  suspendedAt: string | null;
  deletedAt: string | null;
  syncedAt: string | null;
  createdAt: string;
  repositoryCount: number;
  configureUrl: string;
};

export type WebhookDelivery = {
  deliveryId: string;
  event: string;
  action: string | null;
  repository: string | null;
  status: "RECEIVED" | "QUEUED" | "IGNORED";
  note: string | null;
  receivedAt: string;
};

export type GitHubStatus = {
  appConfigured: boolean;
  source: "config" | "setup" | null;
  appName: string | null;
  appUrl: string | null;
  appId: string | null;
  slug: string | null;
  webhooksConfigured: boolean;
  signInConfigured: boolean;
  webUrl: string;
  webhookUrl: string;
  installUrl: string | null;
  syncInterval: string;
  installations: GitHubInstallation[];
  deliveries: WebhookDelivery[];
};

export type SetupStatus = {
  configured: boolean;
  source: "config" | "setup" | null;
  codeRequired: boolean;
  publicUrl: string;
  webhooksSuggested: boolean;
  suggestedName: string;
  permissions: Record<string, string>;
  appName?: string | null;
  slug?: string | null;
  owner?: string | null;
  ownerType?: string | null;
  appUrl?: string | null;
  installUrl?: string | null;
  signInConfigured?: boolean;
  webhooksConfigured?: boolean;
};

export type SetupManifest = { action: string; manifest: Record<string, unknown> };

export type ScanRepo = {
  repositoryId: number;
  repository: string;
  status: string;
  commitSha: string | null;
  findingsOpen: number | null;
  findingsNew: number | null;
  findingsResolved: number | null;
  note: string | null;
  completedAt: string | null;
};

export type ScanRun = {
  id: number;
  trigger: string;
  status: "QUEUED" | "RUNNING" | "COMPLETED" | "INCOMPLETE" | "FAILED";
  stage: string;
  requestedBy: string | null;
  requestedAt: string;
  startedAt: string | null;
  completedAt: string | null;
  packagesTotal: number | null;
  packagesFailed: number | null;
  error: string | null;
  remediate: boolean;
  repositories: ScanRepo[] | null;
  attempts: AttemptSummary[] | null;
  reports: ("SUMMARY" | "FAILURES")[] | null;
  emails: EmailDelivery[] | null;
  triggerId: number | null;
  triggerName: string | null;
  notice: string | null;
};

export type TriggerMode = "SCHEDULED" | "CONTINUOUS";
export type Trigger = {
  id: number;
  name: string;
  mode: TriggerMode;
  enabled: boolean;
  repositoryIds: number[] | null;   // null: every enabled repository
  cron: string | null;
  timezone: string;
  pollMinutes: number | null;
  remediate: boolean;
  recipients: string[] | null;      // null: the operators configured on the server
  nextRunAt: string | null;
  lastFiredAt: string | null;
  lastRunId: number | null;
  lastNote: string | null;
};
export type TriggerSettings = Omit<Trigger, "id" | "nextRunAt" | "lastFiredAt" | "lastRunId" | "lastNote">;

export type Outcome = "PR_READY" | "PR_DRAFT" | "BLOCKED" | "NO_ACTION" | "SKIPPED" | "FAILED";

export type AttemptSummary = {
  id: number;
  repositoryId: number;
  status: string;
  outcome: Outcome | null;
  error: string | null;
  prUrl: string | null;
  prNumber: number | null;
  prDraft: boolean | null;
};

export type EmailDelivery = { recipient: string; status: "PENDING" | "SENT" | "FAILED"; attempts: number; sentAt: string | null; lastError: string | null };

export type Evidence = { label: string; url: string };
export type Change = {
  packageName: string;
  fromVersion: string;
  toVersion: string;
  strategy: "VERSION_LITERAL" | "VERSION_PROPERTY" | "PROPERTY_OVERRIDE" | "MANAGED_PIN" | "MANIFEST" | "LOCKFILE" | "OVERRIDE" | "PIN";
  file: string;
  detail: string;
  introducedVia: string[];
  advisories: string[];
  aliases: string[];
  paths: string[][];
  evidence: Evidence[];
};
export type Blocker = { packageName: string; version: string; advisories: string[]; aliases: string[]; reason: string; evidence: Evidence[] };
export type Verification = {
  resolved: boolean;
  targetedCleared: boolean;
  stillPresent: string[];
  remainingAdvisories: string[];
  introducedFindings: string[];
  osvComplete: boolean;
  note: string | null;
};
export type Build = {
  status: "PASSED" | "FAILED" | "TIMED_OUT" | "NOT_RUN";
  command: string;
  runner: string;
  failedStage: string | null;
  durationMs: number;
  errorExcerpt: string[];
  artifacts: { path: string; sha256: string; bytes: number }[];
  note: string | null;
  projects?: { dir: string; ecosystem: Ecosystem; changed: boolean; build: Build }[] | null;
};

export type RepairEdit = { tool: string; file: string; status: "APPLIED" | "REFUSED" | "FAILED"; reason: string | null; linesChanged: number };
export type RepairAttempt = {
  number: number;
  durationMs: number;
  summary: string;
  stopReason: string;
  edits: RepairEdit[];
  buildStatus: Build["status"] | null;
  failedStage: string | null;
  errorExcerpt: string[];
  conversation?: RepairStep[] | null;
};
/** One step of a repair attempt: what the model wrote, or a tool call and its result (text). */
export type RepairStep = {
  kind: "model" | "tool";
  text: string | null;
  tool: string | null;
  path: string | null;
  error: boolean;
  oldText: string | null;
  newText: string | null;
};
export type RepairProvider = "none" | "anthropic" | "openai";
export type RepairSettingsValues = {
  provider: RepairProvider | "recorded";
  model: string;
  baseUrl: string;
  effort: string;
  maxAttempts: number;
  timeLimitMinutes: number;
  maxChangedLines: number;
};
export type RepairSettingsView = RepairStatus & {
  source: "config" | "dashboard" | null;
  editable: boolean;
  problem: string | null;
  settings: RepairSettingsValues;
  keySaved: boolean;
  efforts: string[];
};
/** apiKey: null keeps the saved key, "" removes it. */
export type RepairSettingsUpdate = {
  provider: RepairProvider;
  model: string | null;
  baseUrl: string | null;
  effort: string | null;
  apiKey: string | null;
  maxAttempts: number;
  timeLimitMinutes: number;
  maxChangedLines: number;
};
export type RepairTest = { ok: boolean; provider: string; reply?: string; error?: string; millis: number };
export type Repair = {
  status: "REPAIRED" | "FAILED" | "NO_EDITS" | "ERROR" | "UNAVAILABLE";
  provider: string | null;
  note: string;
  originalStage: string | null;
  originalErrors: string[];
  attempts: RepairAttempt[];
  diff: string | null;
  commit: string | null;
  changedFiles: string[];
  needsReview: string[];
};

export type IntegrationService = {
  name: string; repositoryId: number; port: number | null; healthPath: string | null; env: Record<string, string>; artifact: string | null;
};
export type IntegrationDependency = { name: string; image: string; port: number; env: Record<string, string> };
export type ExpectationOp = "EQUALS" | "CONTAINS" | "EXISTS";
export type Handshake = {
  name: string;
  service: string;
  method: string;
  path: string;
  headers: Record<string, string>;
  body: string | null;
  expectedStatus: number;
  expectations: { path: string; op: ExpectationOp; value: string | null }[];
};
export type IntegrationConfig = {
  services: IntegrationService[];
  dependencies: IntegrationDependency[];
  handshakes: Handshake[];
  suite: { repositoryId: number; command: string } | null;
  allowInternet: boolean | null;
  startupSeconds: number | null;
  /** Set: the test runs as a GitHub Actions workflow instead of in containers. */
  ci: { repositoryId: number; workflow: string; ref: string | null; timeoutMinutes: number; compare: boolean } | null;
};
export type IntegrationRunStatus = "QUEUED" | "RUNNING" | "PASSED" | "FAILED" | "BLOCKED" | "NOT_RUN";
export type IntegrationSetup = {
  id: number;
  name: string;
  enabled: boolean;
  environment: "CONTAINERS" | "CI";
  required: boolean;
  version: number;
  config: IntegrationConfig;
  updatedAt: string;
  lastRun: { id: number; attemptId: number | null; scanRunId: number | null; status: IntegrationRunStatus; createdAt: string; completedAt: string | null } | null;
};
export type IntegrationSettings = { name: string; enabled: boolean; required: boolean; config: IntegrationConfig };
export type IntegrationResult = {
  runId: number;
  setupId: number | null;
  setupName: string | null;
  setupVersion: number;
  required: boolean;
  status: IntegrationRunStatus;
  failedStage: string | null;
  note: string | null;
  services: { name: string; role: "CANDIDATE" | "CURRENT" | "DEPENDENCY"; repository: string | null; commit: string | null; artifact: string | null; sha256: string | null; image: string | null }[];
  checks: { name: string; service: string; request: string; status: "PASSED" | "FAILED" | "NOT_RUN"; expectedStatus: number; actualStatus: number | null; failures: string[]; response: string | null; durationMs: number }[];
  suite: { repository: string; command: string; status: string; durationMs: number } | null;
  withoutUpgrade: IntegrationRunStatus | null;
  errorExcerpt: string[];
  durationMs: number;
  ci?: { repository: string; workflow: string; runId: number | null; url: string | null; conclusion: string | null; failedSteps: string[] } | null;
};
export type IntegrationRun = {
  id: number;
  attemptId: number | null;
  scanRunId: number | null;
  upgradedRepository: string | null;
  status: IntegrationRunStatus;
  result: IntegrationResult | null;
  ciUrl: string | null;
  requestedBy: string | null;
  createdAt: string;
  startedAt: string | null;
  completedAt: string | null;
};

export type Attempt = {
  id: number;
  repositoryId: number;
  repository: string;
  status: "PENDING" | "PLANNING" | "PATCHING" | "RESOLVING" | "BUILDING" | "REPAIRING" | "TESTING" | "PUBLISHING" | "DONE";
  outcome: Outcome | null;
  baseCommit: string | null;
  branch: string | null;
  patchCommit: string | null;
  plan: { changes: Change[]; blockers: Blocker[] } | null;
  verification: Verification | null;
  build: Build | null;
  repair: Repair | null;
  integration: IntegrationResult[] | null;
  error: string | null;
  attempts: number;
  createdAt: string;
  startedAt: string | null;
  completedAt: string | null;
  hasLog: boolean;
  prNumber: number | null;
  prUrl: string | null;
  prDraft: boolean | null;
  prHeadSha: string | null;
};

export type Report = { kind: "SUMMARY" | "FAILURES"; markdown: string; html: string; createdAt: string };

export class ApiError extends Error {
  constructor(public status: number, message: string) {
    super(message);
  }
}

function xsrfToken(): string {
  const match = document.cookie.split("; ").find((c) => c.startsWith("XSRF-TOKEN="));
  return match ? decodeURIComponent(match.split("=")[1]) : "";
}

async function ensureXsrf(): Promise<void> {
  if (!xsrfToken()) await fetch("/api/auth/csrf", { credentials: "same-origin" });
}

async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  const headers: Record<string, string> = { Accept: "application/json" };
  if (method !== "GET") {
    await ensureXsrf();
    headers["X-XSRF-TOKEN"] = xsrfToken();
  }
  if (body !== undefined) headers["Content-Type"] = "application/json";
  const res = await fetch(path, {
    method,
    headers,
    credentials: "same-origin",
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (!res.ok) {
    let message = `${res.status} ${res.statusText}`;
    try {
      const problem = await res.json();
      if (problem?.detail) message = problem.detail;
    } catch {
      /* not JSON */
    }
    throw new ApiError(res.status, message);
  }
  if (res.status === 204) return undefined as T;
  return (await res.json()) as T;
}

export const api = {
  me: () => request<{ username: string }>("GET", "/api/auth/me"),
  providers: () => request<{ password: boolean; github: boolean; setup: boolean }>("GET", "/api/auth/providers"),
  setupStatus: () => request<SetupStatus>("GET", "/api/github/setup"),
  setupManifest: (r: { setupCode?: string; name: string; organization?: string; webhooks: boolean }) =>
    request<SetupManifest>("POST", "/api/github/setup/manifest", r),
  githubStatus: () => request<GitHubStatus>("GET", "/api/github/status"),
  refreshInventory: (id: number) => request<{ queued: boolean }>("POST", `/api/repositories/${id}/inventory`),
  githubSync: () => request<{ queued: boolean }>("POST", "/api/github/sync"),
  async login(username: string, password: string): Promise<void> {
    await fetch("/api/auth/csrf", { credentials: "same-origin" });
    const res = await fetch("/api/auth/login", {
      method: "POST",
      credentials: "same-origin",
      headers: { "Content-Type": "application/x-www-form-urlencoded", "X-XSRF-TOKEN": xsrfToken() },
      body: new URLSearchParams({ username, password }),
    });
    if (!res.ok) throw new ApiError(res.status, res.status === 401 ? "Wrong username or password." : "Sign-in failed.");
    // The token rotates on sign-in; fetch the new one.
    await fetch("/api/auth/csrf", { credentials: "same-origin" });
  },
  logout: () => request<void>("POST", "/api/auth/logout"),
  repositories: () => request<Repository[]>("GET", "/api/repositories"),
  setAiRepair: (id: number, enabled: boolean) => request<Repository>("PUT", `/api/repositories/${id}/ai-repair`, { enabled }),
  updateProjects: (id: number, projects: Pick<RepositoryProject, "dir" | "ecosystem" | "enabled" | "buildCommand">[]) =>
    request<Repository>("PUT", `/api/repositories/${id}/projects`, { projects }),
  repairStatus: () => request<RepairStatus>("GET", "/api/repair"),
  repairSettings: () => request<RepairSettingsView>("GET", "/api/repair/settings"),
  saveRepairSettings: (u: RepairSettingsUpdate) => request<RepairSettingsView>("PUT", "/api/repair/settings", u),
  testRepair: (u: RepairSettingsUpdate) => request<RepairTest>("POST", "/api/repair/test", u),
  registerRepository: (r: { fullName: string; defaultBranch: string; cloneUrl?: string; buildCommand?: string }) =>
    request<{ repository: { id: number; fullName: string }; ingestToken: string }>("POST", "/api/repositories", r),
  findings: (params: { repositoryId?: string; status?: string }) => {
    const q = new URLSearchParams();
    if (params.repositoryId) q.set("repositoryId", params.repositoryId);
    if (params.status) q.set("status", params.status);
    return request<Finding[]>("GET", `/api/findings?${q}`);
  },
  finding: (id: string) => request<FindingDetail>("GET", `/api/findings/${id}`),
  scans: (triggerId?: number) => request<ScanRun[]>("GET", triggerId ? `/api/scans?triggerId=${triggerId}` : "/api/scans"),
  triggers: () => request<Trigger[]>("GET", "/api/triggers"),
  createTrigger: (t: TriggerSettings) => request<Trigger>("POST", "/api/triggers", t),
  updateTrigger: (id: number, t: TriggerSettings) => request<Trigger>("PUT", `/api/triggers/${id}`, t),
  deleteTrigger: (id: number) => request<void>("DELETE", `/api/triggers/${id}`),
  runTrigger: (id: number) => request<{ runId: number }>("POST", `/api/triggers/${id}/run`),
  integrationStatus: () => request<{ available: boolean; reason: string | null }>("GET", "/api/integration/status"),
  integrationSetups: () => request<IntegrationSetup[]>("GET", "/api/integration/setups"),
  createIntegrationSetup: (s: IntegrationSettings) => request<IntegrationSetup>("POST", "/api/integration/setups", s),
  updateIntegrationSetup: (id: number, s: IntegrationSettings) => request<IntegrationSetup>("PUT", `/api/integration/setups/${id}`, s),
  enableIntegrationSetup: (id: number, enabled: boolean) => request<IntegrationSetup>("PUT", `/api/integration/setups/${id}/enabled`, { enabled }),
  deleteIntegrationSetup: (id: number) => request<void>("DELETE", `/api/integration/setups/${id}`),
  integrationRuns: (setupId: number) => request<IntegrationRun[]>("GET", `/api/integration/setups/${setupId}/runs`),
  testIntegrationSetup: (id: number) => request<{ runId: number }>("POST", `/api/integration/setups/${id}/run`),
  scan: (id: string) => request<ScanRun>("GET", `/api/scans/${id}`),
  startScan: (repositoryIds: number[], remediate: boolean) =>
    request<ScanRun>("POST", "/api/scans", { repositoryIds, remediate }),
  attempts: (runId: string) => request<Attempt[]>("GET", `/api/scans/${runId}/attempts`),
  retryAttempt: (id: number) => request<{ scanRunId: number }>("POST", `/api/attempts/${id}/retry`),
  report: (runId: string, kind: string) => request<Report>("GET", `/api/scans/${runId}/reports/${kind}`),
};
