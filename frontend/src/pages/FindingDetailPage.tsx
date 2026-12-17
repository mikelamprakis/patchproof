import { Link, useParams } from "react-router-dom";
import { ArrowLeft, ArrowSquareOut, CheckCircle, Flag, Sparkle, ArrowsClockwise, Wrench } from "@phosphor-icons/react";
import { api, type FindingEvent } from "../api";
import { ErrorAlert, OriginBadge, PathView, SeverityBadge, SkeletonRows, StatusBadge, formatTime, shortSha, useLoad } from "../components/ui";

const EVENT_TEXT: Record<string, { icon: React.ReactNode; text: (e: FindingEvent) => string }> = {
  OPENED: { icon: <Flag size={12} aria-hidden />, text: (e) => `Opened (${String(e.detail.origin ?? "").toLowerCase().replaceAll("_", " ")})` },
  FIX_ANNOUNCED: { icon: <Wrench size={12} aria-hidden />, text: (e) => `Advisory announced a fix: ${(e.detail.fixedVersionsAfter as string[] | undefined)?.join(", ")}` },
  ADVISORY_UPDATED: { icon: <ArrowsClockwise size={12} aria-hidden />, text: () => "Advisory fixed versions changed" },
  RESOLVED: { icon: <CheckCircle size={12} aria-hidden />, text: (e) => `Resolved: ${e.detail.reason ?? ""}` },
  REOPENED: { icon: <Sparkle size={12} aria-hidden />, text: () => "Matched again and reopened" },
};

export function FindingDetailPage() {
  const { id = "" } = useParams();
  const { data: f, error, refresh } = useLoad(() => api.finding(id), [id]);

  return (
    <>
      <Link to="/findings" className="row subtle" style={{ marginBottom: 12, textDecoration: "none", minHeight: 24 }}>
        <ArrowLeft size={16} aria-hidden /> All findings
      </Link>
      {error && <ErrorAlert message={error} onRetry={refresh} />}
      {!f && !error && <div className="card"><SkeletonRows rows={6} /></div>}
      {f && (
        <>
          <div className="page-head">
            <div style={{ minWidth: 0 }}>
              <div className="row" style={{ marginBottom: 8 }}>
                <SeverityBadge severity={f.severity} />
                <StatusBadge status={f.status} />
                <OriginBadge origin={f.origin} />
              </div>
              <h1 className="wrap-anywhere">{f.summary ?? f.advisoryId}</h1>
              <p className="muted wrap-anywhere">
                <span className="mono">{f.packageName}:{f.version}</span> in {f.repository}
              </p>
            </div>
            <a className="btn" href={f.advisoryUrl} target="_blank" rel="noreferrer">
              View on OSV <ArrowSquareOut size={16} aria-hidden />
              <span className="visually-hidden" style={{ position: "absolute", left: -9999 }}>(opens in a new tab)</span>
            </a>
          </div>

          <div className="detail-grid">
            <div className="stack">
              <section className="card" aria-labelledby="paths-title">
                <div className="card-head">
                  <h2 id="paths-title">Dependency paths</h2>
                  <span className="subtle">commit <code>{shortSha(f.lastSeenCommit)}</code></span>
                </div>
                <div className="card-body stack" style={{ gap: 14 }}>
                  {(f.paths ?? []).map((p, i) => (
                    <div key={i}>
                      <div className="subtle">
                        {p.direct ? "Direct dependency" : "Transitive dependency"} of <code>{p.module}</code>{p.project && <> in <code>{p.project}/</code></>}
                      </div>
                      <PathView path={p} />
                    </div>
                  ))}
                  {(!f.paths || f.paths.length === 0) && <p className="subtle">Not present in the latest snapshot.</p>}
                </div>
              </section>

              {f.advisories.map((a) => (
                <section key={a.id} className="card" aria-label={`Advisory ${a.id}`}>
                  <div className="card-head">
                    <h2>{a.id}</h2>
                    <span className="subtle">published {formatTime(a.published)} · modified {formatTime(a.modified)}</span>
                  </div>
                  <div className="card-body stack">
                    {a.withdrawn && <div className="alert info">Withdrawn {formatTime(a.withdrawn)}</div>}
                    <p className="prose">{a.details ?? a.summary}</p>
                    {a.references && a.references.length > 0 && (
                      <div>
                        <h3 style={{ marginBottom: 6 }}>References</h3>
                        <ul style={{ margin: 0, paddingLeft: 18, fontSize: 14 }}>
                          {a.references.map((r, i) => (
                            <li key={i} className="wrap-anywhere">
                              <span className="subtle">{r.type.toLowerCase()}:</span>{" "}
                              <a href={r.url} target="_blank" rel="noreferrer">{r.url}</a>
                            </li>
                          ))}
                        </ul>
                      </div>
                    )}
                  </div>
                </section>
              ))}
            </div>

            <div className="stack">
              <section className="card" aria-labelledby="facts-title">
                <div className="card-head"><h2 id="facts-title">Details</h2></div>
                <div className="card-body">
                  <dl className="dl">
                    <dt>Advisory</dt><dd><a href={f.advisoryUrl} target="_blank" rel="noreferrer">{f.advisoryId}</a></dd>
                    <dt>Aliases</dt><dd>{f.aliases?.join(", ") || "—"}</dd>
                    <dt>Affected</dt><dd className="mono">{f.version}</dd>
                    <dt>Fixed in</dt><dd className="mono">{f.fixedVersions.join(", ") || "No fix published"}</dd>
                    <dt>Ecosystem</dt><dd>{f.ecosystem}</dd>
                    <dt>First seen</dt><dd>{formatTime(f.firstSeenAt)}<br /><span className="subtle">scan <Link to={`/scans/${f.firstSeenScanId}`}>#{f.firstSeenScanId}</Link> · commit <code>{shortSha(f.firstSeenCommit)}</code></span></dd>
                    <dt>Last seen</dt><dd>{formatTime(f.lastSeenAt)}</dd>
                    {f.resolvedAt && (<><dt>Resolved</dt><dd>{formatTime(f.resolvedAt)}</dd></>)}
                  </dl>
                </div>
              </section>
              <section className="card" aria-labelledby="history-title">
                <div className="card-head"><h2 id="history-title">History</h2></div>
                <div className="card-body">
                  <ol className="timeline">
                    {f.events.map((e) => {
                      const t = EVENT_TEXT[e.type] ?? { icon: null, text: () => e.type };
                      return (
                        <li key={e.id}>
                          <span className="dot">{t.icon}</span>
                          <div>
                            <div style={{ fontSize: 14 }}>{t.text(e)}</div>
                            <div className="subtle">
                              {formatTime(e.at)}
                              {e.scanRunId && <> · <Link to={`/scans/${e.scanRunId}`}>scan #{e.scanRunId}</Link></>}
                            </div>
                          </div>
                        </li>
                      );
                    })}
                  </ol>
                </div>
              </section>
            </div>
          </div>
        </>
      )}
    </>
  );
}
