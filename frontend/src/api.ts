// Thin client for the PatchProof API. Session cookie auth; state-changing calls echo the XSRF-TOKEN cookie.

export type DependencyPath = { module: string; scope: string; direct: boolean; path: string[] };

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
  snapshotId: number | null;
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
};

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
  repositories: ScanRepo[] | null;
};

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
  registerRepository: (fullName: string, defaultBranch: string) =>
    request<{ repository: { id: number; fullName: string }; ingestToken: string }>("POST", "/api/repositories", {
      fullName,
      defaultBranch,
    }),
  findings: (params: { repositoryId?: string; status?: string }) => {
    const q = new URLSearchParams();
    if (params.repositoryId) q.set("repositoryId", params.repositoryId);
    if (params.status) q.set("status", params.status);
    return request<Finding[]>("GET", `/api/findings?${q}`);
  },
  finding: (id: string) => request<FindingDetail>("GET", `/api/findings/${id}`),
  scans: () => request<ScanRun[]>("GET", "/api/scans"),
  scan: (id: string) => request<ScanRun>("GET", `/api/scans/${id}`),
  startScan: (repositoryIds: number[]) => request<ScanRun>("POST", "/api/scans", { repositoryIds }),
};
