import { Link, useSearchParams } from "react-router-dom";
import { Bug, CheckCircle } from "@phosphor-icons/react";
import { api } from "../api";
import { ErrorAlert, OriginBadge, PathView, SeverityBadge, SkeletonRows, StatusBadge, relativeTime, useLoad, projectFolder } from "../components/ui";

const SEVERITY_ORDER: Record<string, number> = { CRITICAL: 0, HIGH: 1, MODERATE: 2, MEDIUM: 2, LOW: 3 };

export function FindingsPage() {
  const [params, setParams] = useSearchParams();
  const repositoryId = params.get("repositoryId") ?? "";
  const status = params.get("status") ?? "OPEN";

  const { data: repos } = useLoad(api.repositories, []);
  const { data: findings, error, refresh } = useLoad(
    () => api.findings({ repositoryId, status: status === "ALL" ? "" : status }),
    [repositoryId, status],
  );

  const setParam = (key: string, value: string) => {
    const next = new URLSearchParams(params);
    if (value) next.set(key, value);
    else next.delete(key);
    setParams(next, { replace: true });
  };

  const sorted = [...(findings ?? [])].sort(
    (a, b) =>
      (a.status === b.status ? 0 : a.status === "OPEN" ? -1 : 1) ||
      (SEVERITY_ORDER[a.severity ?? ""] ?? 9) - (SEVERITY_ORDER[b.severity ?? ""] ?? 9) ||
      b.firstSeenAt.localeCompare(a.firstSeenAt),
  );

  return (
    <>
      <div className="page-head">
        <div>
          <h1>Findings</h1>
          <p className="muted">One finding per repository, advisory, package and version.</p>
        </div>
      </div>

      <section className="card">
        <div className="card-head">
          <div className="filters">
            <label className="field">
              Repository
              <select value={repositoryId} onChange={(e) => setParam("repositoryId", e.target.value)}>
                <option value="">All repositories</option>
                {repos?.map((r) => (
                  <option key={r.id} value={r.id}>{r.fullName}</option>
                ))}
              </select>
            </label>
            <div className="field" role="group" aria-label="Status">
              <span>Status</span>
              <div className="segmented">
                {["OPEN", "RESOLVED", "ALL"].map((s) => (
                  <button key={s} aria-pressed={status === s} onClick={() => setParam("status", s)}>
                    {s.charAt(0) + s.slice(1).toLowerCase()}
                  </button>
                ))}
              </div>
            </div>
          </div>
          {findings && <span className="subtle num" aria-live="polite">{findings.length} findings</span>}
        </div>

        {error && <div className="card-body"><ErrorAlert message={error} onRetry={refresh} /></div>}
        {!findings && !error && <SkeletonRows rows={5} />}
        {findings && findings.length === 0 && (
          <div className="empty">
            {status === "OPEN" ? <CheckCircle size={32} aria-hidden /> : <Bug size={32} aria-hidden />}
            <p>{status === "OPEN" ? "No open findings for this filter." : "Nothing here yet."}</p>
          </div>
        )}
        {findings && findings.length > 0 && (
          <ul className="finding-list">
            {sorted.map((f) => (
              <li key={f.id} className="finding-item">
                <Link to={`/findings/${f.id}`} className="finding-link">
                  <div className="stack" style={{ gap: 6, alignItems: "flex-start" }}>
                    <SeverityBadge severity={f.severity} />
                    {f.status === "RESOLVED" && <StatusBadge status="RESOLVED" />}
                  </div>
                  <div style={{ minWidth: 0 }}>
                    <div className="finding-title">
                      <span className="mono wrap-anywhere">{f.packageName}:{f.version}</span>
                      <OriginBadge origin={f.origin} />
                    </div>
                    <div className="finding-summary">
                      <strong style={{ color: "var(--text)", fontWeight: 500 }}>{f.advisoryId}</strong>
                      {f.aliases?.length ? ` · ${f.aliases.join(", ")}` : ""} — {f.summary ?? "No summary"}
                    </div>
                    {f.paths?.[0] && <PathView path={f.paths[0]} />}
                    {f.paths?.some((p) => p.project) && (
                      <div className="subtle" style={{ marginTop: 4 }}>in {[...new Set(f.paths.map((p) => projectFolder(p.project)))].join(", ")}</div>
                    )}
                    {f.paths && f.paths.length > 1 && (
                      <div className="subtle" style={{ marginTop: 4 }}>+{f.paths.length - 1} more path{f.paths.length > 2 ? "s" : ""}</div>
                    )}
                  </div>
                  <div className="finding-meta">
                    <div className="wrap-anywhere" style={{ color: "var(--text-muted)" }}>{f.repository}</div>
                    <div>
                      {f.fixedVersions.length > 0 ? `Fix: ${f.fixedVersions.join(", ")}` : "No fix published"}
                    </div>
                    <div>first seen {relativeTime(f.firstSeenAt)}</div>
                  </div>
                </Link>
              </li>
            ))}
          </ul>
        )}
      </section>
    </>
  );
}
