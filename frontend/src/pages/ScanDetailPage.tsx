import { useState } from "react";
import { Link, useParams } from "react-router-dom";
import {
  ArrowLeft, ArrowSquareOut, ArrowsClockwise, CheckCircle, EnvelopeSimple, FileText, GitPullRequest,
  Prohibit, Sparkle, Terminal, WarningOctagon, XCircle,
} from "@phosphor-icons/react";
import { api, type Attempt, type EmailDelivery, type Outcome, type Repair, type RepairStep, type ScanRun } from "../api";
import { ECOSYSTEM, ErrorAlert, SkeletonRows, StatusBadge, duration, formatTime, projectFolder, shortSha, useLoad } from "../components/ui";
import { IntegrationResultView } from "../components/IntegrationResult";
import { RunCard, isActive } from "./ScansPage";

const ATTEMPT_STAGES = ["PENDING", "PLANNING", "PATCHING", "RESOLVING", "BUILDING", "REPAIRING", "TESTING", "PUBLISHING", "DONE"];
const ATTEMPT_STAGE_LABEL: Record<string, string> = {
  PENDING: "Waiting for a worker",
  PLANNING: "Choosing fixed versions",
  PATCHING: "Patching on an isolated branch",
  RESOLVING: "Resolving and re-checking OSV",
  BUILDING: "Building and testing",
  REPAIRING: "Repairing the build and rebuilding",
  TESTING: "Testing it with its other services",
  PUBLISHING: "Pushing and opening the PR",
};

const OUTCOME: Record<Outcome, { cls: string; label: string; icon: React.ReactNode }> = {
  PR_READY: { cls: "ok", label: "Ready PR", icon: <CheckCircle weight="fill" aria-hidden /> },
  PR_DRAFT: { cls: "warn", label: "Draft PR", icon: <GitPullRequest weight="fill" aria-hidden /> },
  BLOCKED: { cls: "outline", label: "Blocked", icon: <Prohibit aria-hidden /> },
  NO_ACTION: { cls: "outline", label: "Nothing to fix", icon: <CheckCircle aria-hidden /> },
  SKIPPED: { cls: "outline", label: "Skipped", icon: <Prohibit aria-hidden /> },
  FAILED: { cls: "fail", label: "Failed", icon: <XCircle weight="fill" aria-hidden /> },
};

const STRATEGY: Record<string, string> = {
  VERSION_LITERAL: "Version edited",
  VERSION_PROPERTY: "Property edited",
  PROPERTY_OVERRIDE: "Property override",
  MANAGED_PIN: "Managed pin",
  MANIFEST: "Version edited",
  LOCKFILE: "Lockfile only",
  OVERRIDE: "Override added",
  PIN: "Pin added",
};

export function ScanDetailPage() {
  const { id = "" } = useParams();
  const run = useLoad(() => api.scan(id), [id], isActive);
  const attempts = useLoad(() => api.attempts(id), [id], (list) => list.some((a) => a.status !== "DONE") || (run.data ? isActive(run.data) : true));

  const refreshAll = () => {
    run.refresh();
    attempts.refresh();
  };

  return (
    <>
      <Link to="/scans" className="back-link"><ArrowLeft size={16} aria-hidden /> All runs</Link>
      <div className="page-head">
        <div>
          <div className="row" style={{ gap: 10 }}>
            <h1>Run #{id}</h1>
            {run.data && <StatusBadge status={run.data.status} />}
            {run.data && <span className="badge outline">{run.data.trigger.toLowerCase()}</span>}
          </div>
          {run.data && (
            <p className="muted">
              {run.data.requestedBy ? `Requested by ${run.data.requestedBy} · ` : ""}
              {formatTime(run.data.requestedAt)}
              {run.data.completedAt && ` · finished in ${duration(run.data.startedAt, run.data.completedAt)}`}
            </p>
          )}
        </div>
        {run.data && <ReportLinks run={run.data} />}
      </div>

      {run.error && <ErrorAlert message={run.error} onRetry={run.refresh} />}
      {!run.data && !run.error && <div className="card"><SkeletonRows rows={5} /></div>}

      {run.data && (
        <div className="stack">
          {run.data.remediate && (
            <section aria-labelledby="remediation-title" className="stack">
              <div className="section-head">
                <h2 id="remediation-title">Upgrade PRs</h2>
                <p className="subtle">
                  Verified candidates on an isolated branch. Nothing is merged or deployed; merging follows each
                  repository's review rules.
                </p>
              </div>
              {attempts.error && <ErrorAlert message={attempts.error} onRetry={attempts.refresh} />}
              {attempts.data && attempts.data.length === 0 && (
                <div className="card empty">
                  <GitPullRequest size={32} aria-hidden />
                  <p>{isActive(run.data) ? "Patch attempts start after detection finishes." : "No repository needed a patch attempt."}</p>
                </div>
              )}
              {attempts.data?.map((a) => <AttemptCard key={a.id} attempt={a} onRetried={refreshAll} />)}
            </section>
          )}

          <RunCard run={run.data} />

          {run.data.remediate && <EmailCard emails={run.data.emails ?? []} active={isActive(run.data)} />}
        </div>
      )}
    </>
  );
}

function ReportLinks({ run }: { run: ScanRun }) {
  const reports = run.reports ?? [];
  if (!run.remediate) return null;
  if (reports.length === 0) {
    return <span className="subtle">{isActive(run) ? "Reports are written when every repository is done." : "No reports."}</span>;
  }
  return (
    <div className="row">
      <Link className="btn" to={`/scans/${run.id}/reports/summary`}><FileText size={18} aria-hidden /> Run report</Link>
      {reports.includes("FAILURES") && (
        <Link className="btn" to={`/scans/${run.id}/reports/failures`}>
          <WarningOctagon size={18} aria-hidden /> Failure report
        </Link>
      )}
    </div>
  );
}

function AttemptCard({ attempt: a, onRetried }: { attempt: Attempt; onRetried: () => void }) {
  const [retrying, setRetrying] = useState(false);
  const [retryError, setRetryError] = useState<string | null>(null);
  const done = a.status === "DONE";
  const outcome = a.outcome ? OUTCOME[a.outcome] : null;
  const stageIndex = Math.max(0, ATTEMPT_STAGES.indexOf(a.status));
  const changes = a.plan?.changes ?? [];
  const blockers = a.plan?.blockers ?? [];

  const retry = async () => {
    setRetrying(true);
    setRetryError(null);
    try {
      await api.retryAttempt(a.id);
      onRetried();
    } catch (e) {
      setRetryError(e instanceof Error ? e.message : String(e));
    } finally {
      setRetrying(false);
    }
  };

  return (
    <article className="card" aria-labelledby={`attempt-${a.id}`}>
      <div className="card-head">
        <div className="row" style={{ gap: 10, minWidth: 0 }}>
          <h3 id={`attempt-${a.id}`} className="wrap-anywhere">{a.repository}</h3>
          {outcome ? (
            <span className={`badge ${outcome.cls}`}>{outcome.icon}{outcome.label}</span>
          ) : (
            <StatusBadge status={a.status === "PENDING" ? "PENDING" : "RUNNING"} />
          )}
        </div>
        <div className="row">
          {a.prUrl && (
            <a className="btn btn-sm" href={a.prUrl} target="_blank" rel="noreferrer">
              <GitPullRequest size={16} aria-hidden /> PR #{a.prNumber}{a.prDraft ? " (draft)" : ""}
              <ArrowSquareOut size={14} aria-hidden />
            </a>
          )}
          {a.hasLog && (
            <a className="btn btn-sm btn-ghost" href={`/api/attempts/${a.id}/log`} target="_blank" rel="noreferrer">
              <Terminal size={16} aria-hidden /> Log
            </a>
          )}
          {(a.outcome === "FAILED" || a.outcome === "SKIPPED") && (
            <button className="btn btn-sm" onClick={retry} disabled={retrying}>
              <ArrowsClockwise size={16} aria-hidden /> {retrying ? "Retrying…" : "Retry"}
            </button>
          )}
        </div>
      </div>

      <div className="card-body stack" style={{ gap: 14 }}>
        {!done && (
          <div aria-live="polite">
            <div className="row" style={{ justifyContent: "space-between", marginBottom: 6 }}>
              <span style={{ fontSize: 14 }}>{ATTEMPT_STAGE_LABEL[a.status] ?? a.status}…</span>
              <span className="subtle">step {stageIndex + 1} of {ATTEMPT_STAGES.length - 1}</span>
            </div>
            <div className="progress" role="progressbar" aria-valuemin={0} aria-valuemax={ATTEMPT_STAGES.length - 1} aria-valuenow={stageIndex + 1}>
              <span style={{ width: `${((stageIndex + 1) / (ATTEMPT_STAGES.length - 1)) * 100}%` }} />
            </div>
          </div>
        )}

        {(a.error || retryError) && <ErrorAlert message={retryError ?? a.error ?? ""} />}

        {(done && a.outcome && ["PR_READY", "PR_DRAFT"].includes(a.outcome)) || a.verification || a.build ? (
          <ul className="checks" aria-label="Checks on the candidate">
            <Check
              ok={a.verification ? a.verification.resolved && a.verification.stillPresent.length === 0 && a.verification.targetedCleared : null}
              label="Targeted advisories cleared"
              detail={a.verification && !a.verification.targetedCleared
                ? [...a.verification.stillPresent, ...a.verification.remainingAdvisories].join(", ") || "dependency resolution failed"
                : undefined}
            />
            <Check
              ok={a.verification ? a.verification.introducedFindings.length === 0 && a.verification.osvComplete : null}
              label={a.verification?.introducedFindings.length ? "New advisories introduced" : "No new advisories introduced"}
              detail={a.verification?.introducedFindings.join(", ") || a.verification?.note || undefined}
            />
            <Check
              ok={a.build ? a.build.status === "PASSED" : null}
              label={a.build ? (a.build.status === "PASSED" ? (a.build.note ? "Passed, with a note" : "Build and tests passed") : a.build.status === "NOT_RUN" ? "Build not run" : `Build failed${a.build.failedStage ? ` at ${a.build.failedStage}` : ""}`) : "Build"}
              detail={a.build?.projects?.length ? a.build.status === "PASSED"
                ? `${a.build.projects.length} project${a.build.projects.length === 1 ? "" : "s"} built`
                : `in ${a.build.projects.filter((p) => p.build.status !== "PASSED").map((p) => projectFolder(p.dir)).join(", ")}` : a.build ? `${a.build.command} · ${(a.build.durationMs / 1000).toFixed(1)} s${a.build.note ? ` · ${a.build.note}` : ""}` : undefined}
            />
            {a.repair && a.repair.status !== "UNAVAILABLE" && (
              <Check
                ok={a.repair.status === "REPAIRED" ? a.repair.needsReview.length === 0 : false}
                label={a.repair.status === "REPAIRED"
                  ? a.repair.needsReview.length === 0 ? "Repaired automatically" : "Repaired automatically, needs review"
                  : "Automated repair did not fix the build"}
                detail={a.repair.status === "REPAIRED"
                  ? `the upgrade broke ${a.repair.originalStage ?? "the build"}; ${a.repair.changedFiles.length} file${a.repair.changedFiles.length === 1 ? "" : "s"} changed`
                  : a.repair.note}
              />
            )}
            {a.integration?.map((t) => (
              <Check
                key={t.runId}
                ok={t.status === "NOT_RUN" ? null : t.status === "PASSED"}
                label={t.status === "PASSED" ? "Integration test passed" : t.status === "NOT_RUN" ? "Integration test not run"
                  : t.status === "FAILED" ? "Integration test failed" : "Integration test could not run"}
                detail={`${t.setupName}${t.required ? "" : " · warning only"}`}
              />
            ))}
          </ul>
        ) : null}

        {!!a.build?.projects?.length && (
          <ul className="project-builds" aria-label="Builds per project">
            {a.build.projects.map((p) => (
              <li key={`${p.dir}:${p.ecosystem}`}>
                {p.build.status === "PASSED"
                  ? <CheckCircle size={18} weight="fill" className="ok-fg" aria-label="Passed" />
                  : <XCircle size={18} weight="fill" className="fail-fg" aria-label="Failed" />}
                <div>
                  <code>{projectFolder(p.dir)}</code> <span className="badge outline">{ECOSYSTEM[p.ecosystem] ?? p.ecosystem}</span>{" "}
                  {p.build.status === "PASSED" ? "passed" : p.build.status === "NOT_RUN" ? "not built" : `failed${p.build.failedStage ? ` at ${p.build.failedStage}` : ""}`}
                  <div className="subtle wrap-anywhere">
                    {p.build.command} · {(p.build.durationMs / 1000).toFixed(1)} s
                    {!p.changed && " · not changed, built for the integration tests"}
                    {p.build.note && ` · ${p.build.note}`}
                  </div>
                </div>
              </li>
            ))}
          </ul>
        )}

        {changes.length > 0 && (
          <div className="table-wrap bordered">
            <table className="changes-table">
              <thead>
                <tr>
                  <th>Package</th>
                  <th>Upgrade</th>
                  <th>Change</th>
                  <th>Advisories</th>
                </tr>
              </thead>
              <tbody>
                {changes.map((c, i) => (
                  <tr key={i}>
                    <td>
                      <code className="wrap-anywhere">{c.packageName}</code>
                      {c.introducedVia.length > 0 && (
                        <div className="subtle">transitive via <code>{c.introducedVia.join(", ")}</code></div>
                      )}
                    </td>
                    <td className="num" style={{ whiteSpace: "nowrap" }} data-label="Upgrade">
                      {c.fromVersion} → <strong>{c.toVersion}</strong>
                    </td>
                    <td data-label="Change">
                      <span className="badge outline">{STRATEGY[c.strategy] ?? c.strategy}</span>
                      <div className="subtle">{c.file}</div>
                    </td>
                    <td data-label="Advisories">
                      <div className="advisory-list">
                        {c.advisories.map((id) => (
                          <a key={id} href={`https://osv.dev/vulnerability/${id}`} target="_blank" rel="noreferrer" className="mono">{id}</a>
                        ))}
                      </div>
                      {c.aliases.length > 0 && <div className="subtle">{c.aliases.join(", ")}</div>}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}

        {blockers.length > 0 && (
          <div className="blockers">
            <h4><Prohibit size={16} aria-hidden /> No usable fix</h4>
            <ul>
              {blockers.map((b, i) => (
                <li key={i}>
                  <code className="wrap-anywhere">{b.packageName}:{b.version}</code>{" "}
                  <span className="subtle">{b.advisories.join(", ")}{b.aliases.length ? ` (${b.aliases.join(", ")})` : ""}</span>
                  <div>{b.reason}</div>
                  {b.evidence.length > 0 && (
                    <div className="row" style={{ gap: 12, marginTop: 2 }}>
                      {b.evidence.slice(0, 3).map((e) => (
                        <a key={e.url} href={e.url} target="_blank" rel="noreferrer" className="subtle">{e.label}</a>
                      ))}
                    </div>
                  )}
                </li>
              ))}
            </ul>
          </div>
        )}

        {a.build && a.build.errorExcerpt.length > 0 && (
          <details className="excerpt">
            <summary>Build errors ({a.build.errorExcerpt.length} lines)</summary>
            <pre>{a.build.errorExcerpt.join("\n")}</pre>
          </details>
        )}

        {a.repair && <RepairPanel repair={a.repair} />}

        {a.integration?.filter((t) => t.status !== "NOT_RUN").map((t) => <IntegrationResultView key={t.runId} result={t} />)}

        {(a.baseCommit || a.patchCommit) && (
          <dl className="dl compact">
            <dt>Base commit</dt><dd><code title={a.baseCommit ?? ""}>{shortSha(a.baseCommit)}</code></dd>
            {a.patchCommit && (<><dt>Candidate</dt><dd><code title={a.patchCommit}>{shortSha(a.patchCommit)}</code> on <code>{a.branch}</code></dd></>)}
            {a.build && a.build.artifacts.length > 0 && (
              <>
                <dt>Built artifacts</dt>
                <dd>
                  {a.build.artifacts.map((art) => (
                    <div key={art.path} className="artifact">
                      <code className="wrap-anywhere">{art.path}</code>
                      <code className="digest" title={art.sha256}>sha256 {art.sha256.slice(0, 16)}…</code>
                    </div>
                  ))}
                </dd>
              </>
            )}
            <dt>Timing</dt>
            <dd>{formatTime(a.startedAt)}{a.completedAt ? ` · ${duration(a.startedAt, a.completedAt)}` : ""}{a.attempts > 1 ? ` · ${a.attempts} tries` : ""}</dd>
          </dl>
        )}
      </div>
    </article>
  );
}

const EDIT_STATUS: Record<string, string> = { APPLIED: "ok", REFUSED: "fail", FAILED: "warn" };

/** What the AI repair changed and why, attempt by attempt, with the diff. */
function RepairPanel({ repair }: { repair: Repair }) {
  if (repair.status === "UNAVAILABLE") {
    return <p className="subtle repair-note"><Sparkle size={16} aria-hidden /> {repair.note}</p>;
  }
  const repaired = repair.status === "REPAIRED";
  return (
    <section className="repair" aria-label="Automated repair">
      <div className="repair-head">
        <h4 className="row"><Sparkle size={16} aria-hidden /> Automated repair</h4>
        <span className={`badge ${repaired ? (repair.needsReview.length ? "warn" : "ok") : "fail"}`}>
          {repaired ? (repair.needsReview.length ? "Needs review" : "Build passes") : "Not repaired"}
        </span>
      </div>
      <p className="subtle">
        {repair.note} Proposed by {repair.provider}; PatchProof applied the edits within its limits and reran the original build.
      </p>
      {repair.needsReview.length > 0 && (
        <div className="alert warn-soft" role="note">Review before merging: {repair.needsReview.join(", ")}</div>
      )}
      <ol className="repair-attempts">
        {repair.attempts.map((t) => (
          <li key={t.number}>
            <div className="row" style={{ justifyContent: "space-between", gap: 8 }}>
              <span style={{ fontWeight: 500 }}>Attempt {t.number}</span>
              <span className="subtle">
                {t.buildStatus == null ? "not rebuilt" : t.buildStatus === "PASSED" ? "rebuild passed" : `rebuild ${t.buildStatus.toLowerCase()}${t.failedStage ? ` at ${t.failedStage}` : ""}`}
                {" · "}{(t.durationMs / 1000).toFixed(1)} s
              </span>
            </div>
            <blockquote className="wrap-anywhere">{t.summary}</blockquote>
            {t.edits.length > 0 && (
              <ul className="repair-edits">
                {t.edits.map((e, i) => (
                  <li key={i}>
                    <span className={`badge ${EDIT_STATUS[e.status] ?? "outline"}`}>{e.status.toLowerCase()}</span>{" "}
                    <code className="wrap-anywhere">{e.file}</code>
                    {e.linesChanged > 0 && <span className="subtle"> · {e.linesChanged} line{e.linesChanged === 1 ? "" : "s"}</span>}
                    {e.reason && <div className="subtle">{e.reason}</div>}
                  </li>
                ))}
              </ul>
            )}
            {t.conversation && t.conversation.length > 0 && <Conversation steps={t.conversation} />}
          </li>
        ))}
      </ol>
      {repair.diff && (
        <details className="excerpt" open={repaired}>
          <summary>{repaired ? "Repair diff" : "Discarded repair diff"}</summary>
          <pre className="diff">
            {repair.diff.split("\n").map((line, i) => (
              <span key={i} className={line.startsWith("+") && !line.startsWith("+++") ? "add" : line.startsWith("-") && !line.startsWith("---") ? "del" : line.startsWith("@@") ? "hunk" : undefined}>
                {line}{"\n"}
              </span>
            ))}
          </pre>
        </details>
      )}
      {repaired && repair.originalErrors.length > 0 && (
        <details className="excerpt">
          <summary>Original build errors ({repair.originalErrors.length} lines)</summary>
          <pre>{repair.originalErrors.join("\n")}</pre>
        </details>
      )}
    </section>
  );
}

/** The attempt step by step: what the model wrote and each file it read or changed, with PatchProof's answer. */
function Conversation({ steps }: { steps: RepairStep[] }) {
  const calls = steps.filter((s) => s.kind === "tool").length;
  return (
    <details className="excerpt conversation">
      <summary>Conversation ({calls} tool call{calls === 1 ? "" : "s"})</summary>
      <ol className="steps-log">
        {steps.map((s, i) => s.kind === "model" ? (
          <li key={i} className="step-model">
            <span className="step-who">Model</span>
            <p className="wrap-anywhere">{s.text}</p>
          </li>
        ) : (
          <li key={i} className={s.error ? "step-tool step-error" : "step-tool"}>
            <span className="step-who">{s.tool === "read_file" ? "Read" : s.tool === "replace_in_file" ? "Edit" : s.tool}</span>
            <div style={{ minWidth: 0 }}>
              <code className="wrap-anywhere">{s.path ?? "(no path)"}</code>
              {(s.oldText != null || s.newText != null) && (
                <pre className="diff step-edit">
                  {(s.oldText ?? "").split("\n").map((l, n) => <span key={`o${n}`} className="del">- {l}{"\n"}</span>)}
                  {(s.newText ?? "").split("\n").map((l, n) => <span key={`n${n}`} className="add">+ {l}{"\n"}</span>)}
                </pre>
              )}
              <div className={s.error ? "fail-fg" : "subtle"}>
                <span className="sr-only">{s.error ? "Refused or failed: " : "Result: "}</span>{s.text}
              </div>
            </div>
          </li>
        ))}
      </ol>
    </details>
  );
}

function Check({ ok, label, detail }: { ok: boolean | null; label: string; detail?: string }) {
  const icon = ok === null ? <span className="check-dot" aria-hidden /> : ok
    ? <CheckCircle size={18} weight="fill" className="ok-fg" aria-hidden />
    : <XCircle size={18} weight="fill" className="fail-fg" aria-hidden />;
  return (
    <li>
      {icon}
      <div style={{ minWidth: 0 }}>
        <span className="sr-only">{ok === null ? "Not checked: " : ok ? "Passed: " : "Failed: "}</span>
        <span style={{ fontWeight: 500 }}>{label}</span>
        {detail && <div className="subtle wrap-anywhere">{detail}</div>}
      </div>
    </li>
  );
}

function EmailCard({ emails, active }: { emails: EmailDelivery[]; active: boolean }) {
  return (
    <section className="card" aria-labelledby="email-title">
      <div className="card-head">
        <h2 id="email-title" className="row"><EnvelopeSimple size={18} aria-hidden /> Operator email</h2>
        <span className="subtle">One summary per recipient. Contains links only, never logs.</span>
      </div>
      {emails.length === 0 ? (
        <div className="card-body subtle">{active ? "Sent after the reports are written." : "No email was queued for this run."}</div>
      ) : (
        <div className="table-wrap">
          <table>
            <thead>
              <tr><th>Recipient</th><th>Status</th><th>Attempts</th><th>Sent</th></tr>
            </thead>
            <tbody>
              {emails.map((e) => (
                <tr key={e.recipient}>
                  <td className="wrap-anywhere">{e.recipient}</td>
                  <td>
                    <span className={`badge ${e.status === "SENT" ? "ok" : e.status === "FAILED" ? "fail" : ""}`}>
                      {e.status === "SENT" ? <CheckCircle weight="fill" aria-hidden /> : e.status === "FAILED" ? <XCircle weight="fill" aria-hidden /> : null}
                      {e.status.charAt(0) + e.status.slice(1).toLowerCase()}
                    </span>
                    {e.lastError && <div className="subtle" style={{ color: "var(--fail-fg)" }}>{e.lastError}</div>}
                  </td>
                  <td className="num">{e.attempts}</td>
                  <td>{formatTime(e.sentAt)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}
