import { ArrowSquareOut, CheckCircle, CircleNotch, Clock, MinusCircle, PlugsConnected, Prohibit, XCircle } from "@phosphor-icons/react";
import type { IntegrationResult, IntegrationRunStatus } from "../api";
import { shortSha } from "./ui";

const STATUS: Record<IntegrationRunStatus, { cls: string; label: string; icon: React.ReactNode }> = {
  QUEUED: { cls: "", label: "Queued", icon: <Clock aria-hidden /> },
  RUNNING: { cls: "info", label: "Testing", icon: <CircleNotch className="spin" aria-hidden /> },
  PASSED: { cls: "ok", label: "Passed", icon: <CheckCircle weight="fill" aria-hidden /> },
  FAILED: { cls: "fail", label: "Failed", icon: <XCircle weight="fill" aria-hidden /> },
  BLOCKED: { cls: "warn", label: "Could not run", icon: <Prohibit weight="bold" aria-hidden /> },
  NOT_RUN: { cls: "outline", label: "Not run", icon: <MinusCircle aria-hidden /> },
};

export function IntegrationStatusBadge({ status }: { status: IntegrationRunStatus }) {
  const s = STATUS[status];
  return <span className={`badge ${s.cls}`}>{s.icon}{s.label}</span>;
}

const ROLE = { CANDIDATE: "Upgraded", CURRENT: "Current version", DEPENDENCY: "Supporting container" };

/** What was tested, each handshake with what came back, and the test command. */
export function IntegrationResultView({ result: r, heading = true }: { result: IntegrationResult; heading?: boolean }) {
  return (
    <section className={`itest ${r.status.toLowerCase()}`} aria-label={`Integration test ${r.setupName ?? ""}`}>
      {heading && (
        <div className="repair-head">
          <h4 className="row"><PlugsConnected size={16} aria-hidden /> Integration test: {r.setupName}</h4>
          <span className="row" style={{ gap: 6 }}>
            {!r.required && <span className="badge outline">Warning only</span>}
            <IntegrationStatusBadge status={r.status} />
          </span>
        </div>
      )}
      {r.note && <p>{r.note}</p>}

      {r.checks.length > 0 && (
        <ul className="handshakes" aria-label="Handshakes">
          {r.checks.map((c) => (
            <li key={c.name}>
              {c.status === "PASSED" ? <CheckCircle size={18} weight="fill" className="ok-fg" aria-hidden />
                : c.status === "FAILED" ? <XCircle size={18} weight="fill" className="fail-fg" aria-hidden />
                : <MinusCircle size={18} className="subtle" aria-hidden />}
              <div style={{ minWidth: 0, flex: 1 }}>
                <span className="sr-only">{c.status === "PASSED" ? "Passed: " : c.status === "FAILED" ? "Failed: " : "Not run: "}</span>
                <span style={{ fontWeight: 500 }}>{c.name}</span>
                <div className="subtle wrap-anywhere">
                  <code>{c.service}</code> <code>{c.request}</code>
                  {c.actualStatus !== null && <> → {c.actualStatus} · {c.durationMs} ms</>}
                </div>
                {c.failures.map((f, i) => <div key={i} className="fail-fg wrap-anywhere">{f}</div>)}
                {c.response && (
                  <details className="excerpt" open={c.status === "FAILED"}>
                    <summary>Response</summary>
                    <pre>{c.response}</pre>
                  </details>
                )}
              </div>
            </li>
          ))}
        </ul>
      )}

      {r.ci && (
        <p className="wrap-anywhere">
          Ran in CI: <code>{r.ci.workflow}</code> in {r.ci.repository}
          {r.ci.url?.startsWith("http") && (
            <> · <a href={r.ci.url} target="_blank" rel="noreferrer">Open workflow run <ArrowSquareOut size={14} aria-hidden /></a></>
          )}
        </p>
      )}

      {r.suite && (
        <p className="wrap-anywhere">
          Test command <code>{r.suite.command}</code> in {r.suite.repository}:{" "}
          <strong>{r.suite.status === "NOT_RUN" ? "not run, because a handshake failed" : r.suite.status.toLowerCase().replace("_", " ")}</strong>
          {r.suite.durationMs > 0 && <span className="subtle"> · {(r.suite.durationMs / 1000).toFixed(1)} s</span>}
        </p>
      )}

      {r.errorExcerpt.length > 0 && (
        <details className="excerpt" open>
          <summary>Last output of the container</summary>
          <pre>{r.errorExcerpt.join("\n")}</pre>
        </details>
      )}

      {r.services.length > 0 && (
        <details className="excerpt">
          <summary>Exactly what was tested</summary>
          <dl className="dl compact tested">
            {r.services.map((s) => (
              <div key={s.name} className="tested-row">
                <dt>{s.name}</dt>
                <dd>
                  <span className={`badge ${s.role === "CANDIDATE" ? "info" : "outline"}`}>{ROLE[s.role]}</span>{" "}
                  {s.image ? <code className="wrap-anywhere">{s.image}</code> : (
                    <>
                      <span className="wrap-anywhere">{s.repository}</span> at <code title={s.commit ?? ""}>{shortSha(s.commit)}</code>
                      {s.sha256 ? (
                        <div className="artifact">
                          <code className="wrap-anywhere">{s.artifact}</code>
                          <code className="digest" title={s.sha256}>sha256 {s.sha256.slice(0, 16)}…</code>
                        </div>
                      ) : <div className="subtle">The workflow did not report the file it tested.</div>}
                    </>
                  )}
                </dd>
              </div>
            ))}
          </dl>
        </details>
      )}
    </section>
  );
}
