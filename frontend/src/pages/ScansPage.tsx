import { Link, useParams } from "react-router-dom";
import { ClockCounterClockwise } from "@phosphor-icons/react";
import { api, type ScanRun } from "../api";
import { ErrorAlert, SkeletonRows, StatusBadge, duration, formatTime, relativeTime, shortSha, useLoad } from "../components/ui";

const STAGES = ["QUEUED", "LOOKUP", "ADVISORIES", "RECONCILE", "DONE"];
const STAGE_LABEL: Record<string, string> = {
  QUEUED: "Queued",
  LOOKUP: "Querying OSV",
  ADVISORIES: "Fetching advisories",
  RECONCILE: "Updating findings",
  DONE: "Done",
};
const active = (runs: ScanRun[]) => runs.some((r) => r.status === "QUEUED" || r.status === "RUNNING");

export function ScansPage() {
  const { id } = useParams();
  const { data: runs, error, refresh } = useLoad(api.scans, [], active);

  return (
    <>
      <div className="page-head">
        <div>
          <h1>Scan runs</h1>
          <p className="muted">Each run checks the current snapshot of every selected repository against OSV.</p>
        </div>
      </div>
      {error && <ErrorAlert message={error} onRetry={refresh} />}
      {!runs && !error && <div className="card"><SkeletonRows rows={5} /></div>}
      {runs && runs.length === 0 && (
        <div className="card empty">
          <ClockCounterClockwise size={32} aria-hidden />
          <p>No scans yet. Start one from <Link to="/">Repositories</Link>.</p>
        </div>
      )}
      <div className="stack">
        {runs?.map((run) => <RunCard key={run.id} run={run} highlighted={String(run.id) === id} />)}
      </div>
    </>
  );
}

function RunCard({ run, highlighted }: { run: ScanRun; highlighted: boolean }) {
  const running = run.status === "QUEUED" || run.status === "RUNNING";
  const stageIndex = Math.max(0, STAGES.indexOf(run.stage));
  const totals = (run.repositories ?? []).reduce(
    (t, r) => ({ created: t.created + (r.findingsNew ?? 0), resolved: t.resolved + (r.findingsResolved ?? 0) }),
    { created: 0, resolved: 0 },
  );

  return (
    <section
      className="card"
      aria-labelledby={`run-${run.id}`}
      style={highlighted ? { borderColor: "var(--ring)", boxShadow: "0 0 0 3px var(--primary-soft)" } : undefined}
    >
      <div className="card-head">
        <div className="row" style={{ gap: 10 }}>
          <h2 id={`run-${run.id}`}>
            <Link to={`/scans/${run.id}`} style={{ color: "inherit", textDecoration: "none" }}>Scan #{run.id}</Link>
          </h2>
          <StatusBadge status={run.status} />
          <span className="badge outline">{run.trigger.toLowerCase()}</span>
        </div>
        <span className="subtle">
          {run.requestedBy ? `by ${run.requestedBy} · ` : ""}
          {relativeTime(run.requestedAt)}
        </span>
      </div>
      <div className="card-body stack" style={{ gap: 12 }}>
        {running && (
          <div aria-live="polite">
            <div className="row" style={{ justifyContent: "space-between", marginBottom: 6 }}>
              <span style={{ fontSize: 14 }}>{STAGE_LABEL[run.stage] ?? run.stage}…</span>
              <span className="subtle">step {stageIndex + 1} of {STAGES.length}</span>
            </div>
            <div className="progress" role="progressbar" aria-valuemin={0} aria-valuemax={STAGES.length} aria-valuenow={stageIndex + 1}>
              <span style={{ width: `${((stageIndex + 1) / STAGES.length) * 100}%` }} />
            </div>
          </div>
        )}
        <dl className="dl" style={{ gridTemplateColumns: "repeat(auto-fit, minmax(140px, max-content) minmax(120px, 1fr))" }}>
          <dt>Started</dt><dd>{formatTime(run.startedAt)}</dd>
          <dt>Completed</dt><dd>{formatTime(run.completedAt)}</dd>
          <dt>Duration</dt><dd className="num">{duration(run.startedAt, run.completedAt)}</dd>
          <dt>Package versions</dt>
          <dd className="num">
            {run.packagesTotal ?? "—"}
            {run.packagesFailed ? <span style={{ color: "var(--warn-fg)" }}> ({run.packagesFailed} could not be checked)</span> : ""}
          </dd>
          <dt>New findings</dt><dd className="num">{totals.created}</dd>
          <dt>Resolved</dt><dd className="num">{totals.resolved}</dd>
        </dl>
        {run.error && <ErrorAlert message={`Run failed: ${run.error}`} />}
      </div>
      <div className="table-wrap" style={{ borderTop: "1px solid var(--border)" }}>
        <table className="scan-table">
          <colgroup>
            <col style={{ width: "auto", minWidth: 180 }} />
            <col style={{ width: 150 }} />
            <col style={{ width: 140 }} />
            <col style={{ width: 80 }} />
            <col style={{ width: 90 }} />
            <col style={{ width: 80 }} />
          </colgroup>
          <thead>
            <tr>
              <th>Repository</th>
              <th>Status</th>
              <th>Commit</th>
              <th>New</th>
              <th>Resolved</th>
              <th>Open</th>
            </tr>
          </thead>
          <tbody>
            {(run.repositories ?? []).map((r) => (
              <tr key={r.repositoryId}>
                <td>
                  <span className="wrap-anywhere" style={{ fontWeight: 500 }}>{r.repository}</span>
                  {r.note && <div className="subtle" style={{ color: r.status === "SKIPPED" ? undefined : "var(--warn-fg)" }}>{r.note}</div>}
                </td>
                <td><StatusBadge status={r.status} /></td>
                <td><code>{shortSha(r.commitSha)}</code></td>
                <td className="num">
                  {r.findingsNew ? (
                    <Link to={`/findings?repositoryId=${r.repositoryId}&status=OPEN`} style={{ fontWeight: 600 }}>+{r.findingsNew}</Link>
                  ) : (r.findingsNew ?? "—")}
                </td>
                <td className="num">{r.findingsResolved ?? "—"}</td>
                <td className="num">{r.findingsOpen ?? "—"}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>
  );
}
