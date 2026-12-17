import { useEffect, useRef, useState } from "react";
import { useSearchParams } from "react-router-dom";
import { ArrowsClockwise, ArrowSquareOut, CheckCircle, Circle, GithubLogo, Plugs } from "@phosphor-icons/react";
import { api, type GitHubStatus } from "../api";
import { useGitHubReturn } from "../components/useGitHubReturn";
import { ErrorAlert, SkeletonRows, relativeTime, useLoad } from "../components/ui";

/** The GitHub App connection: setup checklist, installations, and recent webhook deliveries. */
export function GitHubPage() {
  const [params, setParams] = useSearchParams();
  // Poll briefly after returning from an install so the synced repositories show up without a reload.
  const justInstalled = params.has("setup_action");
  const { data, error, refresh } = useLoad(api.githubStatus, [], () => justInstalled);
  const [syncing, setSyncing] = useState(false);
  const [syncError, setSyncError] = useState<string | null>(null);
  const [queued, setQueued] = useState(false);
  const syncedAfterInstall = useRef(false);
  const { opened } = useGitHubReturn(refresh);

  // Back from installing on GitHub: sync right away rather than waiting for a webhook (off on a laptop) or the timer.
  useEffect(() => {
    if (justInstalled && data?.appConfigured && !syncedAfterInstall.current) {
      syncedAfterInstall.current = true;
      api.githubSync().then(() => window.setTimeout(refresh, 1500)).catch(() => undefined);
    }
  }, [justInstalled, data?.appConfigured, refresh]);

  const syncNow = async () => {
    setSyncing(true);
    setSyncError(null);
    try {
      await api.githubSync();
      setQueued(true);
      window.setTimeout(refresh, 1500);
    } catch (e) {
      setSyncError(e instanceof Error ? e.message : String(e));
    } finally {
      setSyncing(false);
    }
  };

  const active = data?.installations.filter((i) => !i.deletedAt) ?? [];

  return (
    <>
      <div className="page-head">
        <div>
          <h1>GitHub</h1>
          <p className="muted">The PatchProof GitHub App: which accounts installed it and what GitHub has told us.</p>
        </div>
        <div className="row">
          {data?.installUrl && (
            <a className="btn" href={data.installUrl}>
              <GithubLogo size={18} aria-hidden /> {active.length > 0 ? "Add an account" : "Install the app"}
            </a>
          )}
          <button className="btn btn-primary" onClick={syncNow} disabled={!data?.appConfigured || syncing}>
            <ArrowsClockwise size={18} aria-hidden /> {syncing ? "Queuing…" : "Sync now"}
          </button>
        </div>
      </div>

      {justInstalled && (
        <div className="alert success" role="status" style={{ marginBottom: 16 }}>
          <CheckCircle weight="fill" size={20} aria-hidden />
          <div>
            GitHub {params.get("setup_action") === "update" ? "saved the new repository selection" : "installed the app"}.
            PatchProof syncs the repositories and takes their dependency inventories in the background.{" "}
            <button className="link-btn" onClick={() => setParams({})}>Dismiss</button>
          </div>
        </div>
      )}
      {queued && !justInstalled && (
        <div className="alert info" role="status" style={{ marginBottom: 16 }}>
          Sync queued. Repositories, selections and missed pushes are reconciled with GitHub.
        </div>
      )}
      {syncError && <div style={{ marginBottom: 16 }}><ErrorAlert message={syncError} /></div>}
      {error && <ErrorAlert message={error} onRetry={refresh} />}
      {!data && !error && <section className="card"><SkeletonRows /></section>}

      {data && (
        <>
          <div className="conn-grid">
            <Setup status={data} />
            <section className="card" aria-labelledby="installs">
              <div className="card-head">
                <h2 id="installs">Installations</h2>
                <span className="subtle">Re-synced every {humanDuration(data.syncInterval)}</span>
              </div>
              {data.installations.length === 0 ? (
                <div className="empty">
                  <Plugs size={32} aria-hidden />
                  <p>Not installed anywhere yet. Install the app on an account and pick its repositories.</p>
                </div>
              ) : (
                <ul className="install-list">
                  {data.installations.map((i) => (
                    <li key={i.id}>
                      <div>
                        <div className="who">{i.accountLogin}</div>
                        <div className="subtle">
                          {i.deletedAt
                            ? `Uninstalled ${relativeTime(i.deletedAt)}`
                            : `${i.repositorySelection === "all" ? "All repositories" : "Selected repositories"} · ${i.repositoryCount} connected · synced ${relativeTime(i.syncedAt)}`}
                        </div>
                      </div>
                      {i.deletedAt ? (
                        <span className="badge outline">Uninstalled</span>
                      ) : i.suspendedAt ? (
                        <span className="badge warn">Suspended</span>
                      ) : (
                        <a className="btn btn-sm" href={i.configureUrl} target="_blank" rel="noopener" onClick={opened}>
                          Choose repositories <ArrowSquareOut size={16} aria-hidden />
                        </a>
                      )}
                    </li>
                  ))}
                </ul>
              )}
            </section>
          </div>

          <section className="card" aria-labelledby="deliveries">
            <div className="card-head">
              <h2 id="deliveries">Recent webhook deliveries</h2>
              <span className="subtle">Signature-verified; each delivery is handled once.</span>
            </div>
            {data.deliveries.length === 0 ? (
              <div className="empty"><p>No deliveries yet.</p></div>
            ) : (
              <div className="table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>Event</th>
                      <th className="hide-sm">Repository</th>
                      <th>Outcome</th>
                      <th>Received</th>
                    </tr>
                  </thead>
                  <tbody>
                    {data.deliveries.map((d) => (
                      <tr key={d.deliveryId}>
                        <td>
                          <code>{d.event}{d.action ? `.${d.action}` : ""}</code>
                        </td>
                        <td className="hide-sm wrap-anywhere">{d.repository ?? "—"}</td>
                        <td>
                          <span className={`badge ${d.status === "QUEUED" ? "info" : "outline"}`}>
                            {d.status === "QUEUED" ? "Acted on" : d.status === "IGNORED" ? "No action" : "Received"}
                          </span>
                          {d.note && <div className="subtle">{d.note}</div>}
                        </td>
                        <td className="subtle">{relativeTime(d.receivedAt)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </section>
        </>
      )}
    </>
  );
}

function Setup({ status }: { status: GitHubStatus }) {
  const [copied, setCopied] = useState(false);
  const items = [
    { ok: status.appConfigured, label: "App credentials", detail: status.appConfigured
        ? `App ID ${status.appId}, ${status.source === "setup" ? "created by the one-click setup" : "from the configuration file"}`
        : "Set the app ID and private key" },
    { ok: status.webhooksConfigured, label: "Webhook secret", detail: status.webhooksConfigured ? "Deliveries are verified"
        : `Off: PatchProof checks GitHub every ${humanDuration(status.syncInterval)} instead` },
    { ok: status.signInConfigured, label: "Sign in with GitHub", detail: status.signInConfigured ? "Operators can sign in with GitHub" : "Optional: set the OAuth client ID and secret" },
  ];
  const copy = async () => {
    await navigator.clipboard.writeText(status.webhookUrl).catch(() => undefined);
    setCopied(true);
    window.setTimeout(() => setCopied(false), 2000);
  };
  if (!status.appConfigured) {
    return (
      <section className="card" aria-labelledby="setup">
        <div className="card-head">
          <h2 id="setup">Setup</h2>
        </div>
        <div className="empty">
          <GithubLogo size={32} aria-hidden />
          <p>PatchProof has no GitHub App yet. Create one in one click: GitHub hands its keys straight back.</p>
          <a className="btn btn-primary" href="/setup">Connect to GitHub</a>
        </div>
      </section>
    );
  }
  return (
    <section className="card" aria-labelledby="setup">
      <div className="card-head">
        <h2 id="setup">Setup</h2>
        {status.slug && (status.appUrl
          ? <a className="subtle" href={status.appUrl}>{status.appName ?? status.slug}</a>
          : <span className="subtle">{status.appName ?? status.slug}</span>)}
      </div>
      <div className="card-body" style={{ display: "grid", gap: 16 }}>
        <ul className="checklist">
          {items.map((i) => (
            <li key={i.label}>
              {i.ok ? <CheckCircle weight="fill" size={20} className="ok-icon" aria-hidden /> : <Circle size={20} className="no-icon" aria-hidden />}
              <div>
                <div style={{ fontWeight: 500 }}>
                  {i.label} <span className="visually-hidden">{i.ok ? "(done)" : "(not set)"}</span>
                </div>
                <div className="subtle">{i.detail}</div>
              </div>
            </li>
          ))}
        </ul>
        <div>
          <div className="subtle" style={{ marginBottom: 4 }}>Webhook URL to enter in the app settings</div>
          <div className="copy-field">
            <code>{status.webhookUrl}</code>
            <button className="btn btn-sm" onClick={copy} aria-live="polite">{copied ? "Copied" : "Copy"}</button>
          </div>
        </div>
      </div>
    </section>
  );
}

function humanDuration(iso: string): string {
  const m = /^PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?$/.exec(iso);
  if (!m) return iso;
  const [, h, min, s] = m;
  return [h && `${h} h`, min && `${min} min`, s && `${s} s`].filter(Boolean).join(" ") || iso;
}
