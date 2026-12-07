import { useState } from "react";
import { Link, useNavigate } from "react-router-dom";
import { Bug, GitBranch, Play, Plus, Wrench, ClockCounterClockwise, Copy } from "@phosphor-icons/react";
import { api, type Repository } from "../api";
import { ErrorAlert, SkeletonRows, StatusBadge, relativeTime, shortSha, useLoad } from "../components/ui";

export function RepositoriesPage() {
  const navigate = useNavigate();
  const { data: repos, error, refresh } = useLoad(api.repositories, []);
  const [selected, setSelected] = useState<Set<number>>(new Set());
  const [starting, setStarting] = useState(false);
  const [actionError, setActionError] = useState<string | null>(null);
  const [showRegister, setShowRegister] = useState(false);

  const scannable = (repos ?? []).filter((r) => r.enabled && r.snapshotId);
  const totalOpen = (repos ?? []).reduce((n, r) => n + r.openFindings, 0);
  const totalFixable = (repos ?? []).reduce((n, r) => n + r.fixableFindings, 0);
  const lastScan = (repos ?? []).map((r) => r.lastScannedAt).filter(Boolean).sort().at(-1) ?? null;

  const toggle = (id: number) =>
    setSelected((s) => {
      const next = new Set(s);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  const allSelected = scannable.length > 0 && scannable.every((r) => selected.has(r.id));

  const startScan = async () => {
    setStarting(true);
    setActionError(null);
    try {
      const ids = selected.size > 0 ? [...selected] : scannable.map((r) => r.id);
      const run = await api.startScan(ids);
      navigate(`/scans/${run.id}`);
    } catch (e) {
      setActionError(e instanceof Error ? e.message : String(e));
      setStarting(false);
    }
  };

  return (
    <>
      <div className="page-head">
        <div>
          <h1>Repositories</h1>
          <p className="muted">Default-branch dependency inventories and their open advisories.</p>
        </div>
        <div className="row">
          <button className="btn" onClick={() => setShowRegister((v) => !v)} aria-expanded={showRegister}>
            <Plus size={18} aria-hidden /> Add repository
          </button>
          <button className="btn btn-primary" onClick={startScan} disabled={starting || scannable.length === 0}>
            <Play size={18} weight="fill" aria-hidden />
            {starting ? "Starting…" : selected.size > 0 ? `Scan ${selected.size} selected` : "Scan all"}
          </button>
        </div>
      </div>

      {actionError && <div style={{ marginBottom: 16 }}><ErrorAlert message={actionError} /></div>}
      {showRegister && <RegisterRepository onRegistered={refresh} />}

      <section className="kpis" aria-label="Summary">
        <Kpi icon={<GitBranch size={16} aria-hidden />} label="Repositories" value={repos?.length} />
        <Kpi icon={<Bug size={16} aria-hidden />} label="Open findings" value={totalOpen} loading={!repos} />
        <Kpi icon={<Wrench size={16} aria-hidden />} label="With a published fix" value={totalFixable} loading={!repos} />
        <div className="card kpi">
          <div className="kpi-label"><ClockCounterClockwise size={16} aria-hidden /> Last scan</div>
          <div className="kpi-value" style={{ fontSize: 18, marginTop: 8 }}>{repos ? relativeTime(lastScan) : "…"}</div>
        </div>
      </section>

      <section className="card" aria-labelledby="repo-table">
        <div className="card-head">
          <h2 id="repo-table">Inventory</h2>
          <span className="subtle">Select repositories to scan only those.</span>
        </div>
        {error && <div className="card-body"><ErrorAlert message={error} onRetry={refresh} /></div>}
        {!repos && !error && <SkeletonRows />}
        {repos && repos.length === 0 && (
          <div className="empty">
            <GitBranch size={32} aria-hidden />
            <p>No repositories yet. Add one, then upload its dependency tree from CI.</p>
          </div>
        )}
        {repos && repos.length > 0 && (
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th className="check">
                    <input type="checkbox" aria-label="Select all scannable repositories" checked={allSelected}
                      onChange={() => setSelected(allSelected ? new Set() : new Set(scannable.map((r) => r.id)))} />
                  </th>
                  <th className="repo-col">Repository</th>
                  <th>Snapshot</th>
                  <th className="hide-sm">Packages</th>
                  <th>Open findings</th>
                  <th>Last scan</th>
                </tr>
              </thead>
              <tbody>
                {repos.map((r) => (
                  <RepoRow key={r.id} repo={r} checked={selected.has(r.id)} onToggle={() => toggle(r.id)} />
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
    </>
  );
}

function RepoRow({ repo, checked, onToggle }: { repo: Repository; checked: boolean; onToggle: () => void }) {
  const canScan = repo.enabled && !!repo.snapshotId;
  return (
    <tr>
      <td className="check">
        <input type="checkbox" checked={checked} onChange={onToggle} disabled={!canScan}
          aria-label={`Select ${repo.fullName}`} />
      </td>
      <td>
        <div style={{ fontWeight: 500 }} className="wrap-anywhere">{repo.fullName}</div>
        <div className="subtle">{repo.defaultBranch}</div>
      </td>
      <td>
        {repo.commitSha ? (
          <>
            <code title={repo.commitSha}>{shortSha(repo.commitSha)}</code>
            <div className="subtle">imported {relativeTime(repo.importedAt)}</div>
          </>
        ) : (
          <span className="subtle">Waiting for CI upload</span>
        )}
      </td>
      <td className="hide-sm num">
        {repo.packageCount ?? "—"}
        {repo.moduleCount != null && <div className="subtle">{repo.moduleCount} modules</div>}
      </td>
      <td>
        {repo.openFindings > 0 ? (
          <Link to={`/findings?repositoryId=${repo.id}&status=OPEN`} className="num" style={{ fontWeight: 600 }}>
            {repo.openFindings} open
          </Link>
        ) : (
          <span className="num">0</span>
        )}
        {repo.fixableFindings > 0 && <div className="subtle">{repo.fixableFindings} with a fix</div>}
      </td>
      <td>
        <StatusBadge status={repo.lastScanStatus} />
        {repo.lastScanId && (
          <div className="subtle">
            <Link to={`/scans/${repo.lastScanId}`}>#{repo.lastScanId}</Link> · {relativeTime(repo.lastScannedAt)}
          </div>
        )}
      </td>
    </tr>
  );
}

function Kpi({ icon, label, value, loading }: { icon: React.ReactNode; label: string; value?: number; loading?: boolean }) {
  return (
    <div className="card kpi">
      <div className="kpi-label">{icon} {label}</div>
      <div className="kpi-value">{loading || value === undefined ? "…" : value}</div>
    </div>
  );
}

function RegisterRepository({ onRegistered }: { onRegistered: () => void }) {
  const [fullName, setFullName] = useState("");
  const [branch, setBranch] = useState("main");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [token, setToken] = useState<{ repo: string; token: string } | null>(null);
  const [copied, setCopied] = useState(false);

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      const res = await api.registerRepository(fullName.trim(), branch.trim());
      setToken({ repo: res.repository.fullName, token: res.ingestToken });
      setFullName("");
      onRegistered();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  return (
    <section className="card" style={{ marginBottom: 20 }} aria-labelledby="register-title">
      <div className="card-head"><h2 id="register-title">Add repository</h2></div>
      <div className="card-body stack">
        {token ? (
          <div className="alert success" role="status">
            <div className="stack" style={{ gap: 8, minWidth: 0 }}>
              <p>
                <strong>{token.repo}</strong> registered. Store this ingest token as the CI secret
                <code> PATCHPROOF_INGEST_TOKEN</code>. It is shown only once.
              </p>
              <div className="row">
                <code className="wrap-anywhere" style={{ background: "#fff", padding: "4px 8px", borderRadius: 4 }}>{token.token}</code>
                <button className="btn btn-sm" onClick={() => navigator.clipboard.writeText(token.token).then(() => setCopied(true))}>
                  <Copy size={16} aria-hidden /> {copied ? "Copied" : "Copy"}
                </button>
              </div>
            </div>
          </div>
        ) : (
          <form onSubmit={submit} className="filters">
            <label className="field" style={{ flex: "1 1 260px" }}>
              Repository
              <input type="text" placeholder="owner/name" value={fullName} required
                onChange={(e) => setFullName(e.target.value)} aria-describedby="repo-help" />
              <span id="repo-help" className="field-help">As it appears on GitHub, e.g. acme/orders-service</span>
            </label>
            <label className="field" style={{ flex: "0 1 160px" }}>
              Default branch
              <input type="text" value={branch} onChange={(e) => setBranch(e.target.value)} />
              <span className="field-help">&nbsp;</span>
            </label>
            <button className="btn btn-primary" type="submit" disabled={busy || !fullName.trim()} style={{ marginBottom: 26 }}>
              {busy ? "Adding…" : "Add"}
            </button>
          </form>
        )}
        {error && <ErrorAlert message={error} />}
      </div>
    </section>
  );
}
