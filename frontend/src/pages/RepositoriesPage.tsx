import { useState } from "react";
import { Link, useNavigate } from "react-router-dom";
import { Bug, CircleNotch, FolderSimple, GitBranch, GithubLogo, Play, Plus, Wrench, ClockCounterClockwise, Copy } from "@phosphor-icons/react";
import { api, type RepairStatus, type Repository } from "../api";
import { ErrorAlert, SkeletonRows, StatusBadge, relativeTime, shortSha, useLoad } from "../components/ui";

export function RepositoriesPage() {
  const navigate = useNavigate();
  const { data: repos, error, refresh } = useLoad(api.repositories, [], (rs) =>
    rs.some((r) => r.inventoryStatus === "QUEUED" || r.inventoryStatus === "RESOLVING"));
  const [selected, setSelected] = useState<Set<number>>(new Set());
  const [starting, setStarting] = useState(false);
  const [actionError, setActionError] = useState<string | null>(null);
  const [showRegister, setShowRegister] = useState(false);
  const [remediate, setRemediate] = useState(true);
  const { data: repair } = useLoad(api.repairStatus, []);

  const scannable = (repos ?? []).filter((r) => r.enabled && r.snapshotId);
  const removed = (repos ?? []).filter((r) => r.removedAt);
  const [showRemoved, setShowRemoved] = useState(false);
  const visible = (repos ?? []).filter((r) => showRemoved || !r.removedAt);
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
      const run = await api.startScan(ids, remediate);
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
          <label className="toggle" title="After detection, patch, verify and build each repository and open upgrade PRs">
            <input type="checkbox" checked={remediate} onChange={(e) => setRemediate(e.target.checked)} />
            Prepare upgrade PRs
          </label>
          <button className="btn btn-primary" onClick={startScan} disabled={starting || scannable.length === 0}>
            <Play size={18} weight="fill" aria-hidden />
            {starting ? "Starting…" : `Run now${selected.size > 0 ? ` (${selected.size} selected)` : " (all)"}`}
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
          <span className="subtle">
            Select repositories to run only those.
            {removed.length > 0 && (
              <>
                {" "}
                <button className="link-btn" onClick={() => setShowRemoved((v) => !v)} aria-pressed={showRemoved}>
                  {showRemoved ? "Hide" : "Show"} {removed.length} removed from GitHub
                </button>
              </>
            )}
          </span>
        </div>
        {error && <div className="card-body"><ErrorAlert message={error} onRetry={refresh} /></div>}
        {!repos && !error && <SkeletonRows />}
        {repos && repos.length === 0 && (
          <div className="empty">
            <GitBranch size={32} aria-hidden />
            <p>
              No repositories yet. <Link to="/github">Install the GitHub App</Link> on the repositories to watch, or add
              one by hand.
            </p>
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
                {visible.map((r) => (
                  <RepoRow key={r.id} repo={r} checked={selected.has(r.id)} onToggle={() => toggle(r.id)} onChanged={refresh} repair={repair} />
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
    </>
  );
}

const ECOSYSTEM: Record<string, string> = { Maven: "Maven", npm: "npm", PyPI: "Python" };

function RepoRow({ repo, checked, onToggle, onChanged, repair }: {
  repo: Repository; checked: boolean; onToggle: () => void; onChanged: () => void; repair: RepairStatus | null;
}) {
  const canScan = repo.enabled && !!repo.snapshotId;
  return (
    <tr className={repo.removedAt ? "removed" : undefined}>
      <td className="check">
        <input type="checkbox" checked={checked} onChange={onToggle} disabled={!canScan}
          aria-label={`Select ${repo.fullName}`} />
      </td>
      <td>
        <div style={{ fontWeight: 500 }} className="wrap-anywhere">{repo.fullName}</div>
        <div className="subtle row" style={{ gap: 6 }}>
          {repo.defaultBranch}
          {repo.removedAt ? (
            <span className="badge outline">Removed from app</span>
          ) : repo.source === "GITHUB_APP" ? (
            <span className="badge outline" title="Connected through the PatchProof GitHub App">
              <GithubLogo aria-hidden /> App
            </span>
          ) : null}
          {repo.ecosystem && <span className="badge outline">{ECOSYSTEM[repo.ecosystem] ?? repo.ecosystem}</span>}
          {repo.effectiveProjectDir && (
            <span className="badge outline" title={`Project in ${repo.effectiveProjectDir}/${repo.projectDir == null ? " (detected)" : ""}`}>
              <FolderSimple aria-hidden /> {repo.effectiveProjectDir}/
            </span>
          )}
          {!repo.removedAt && <AiRepairToggle repo={repo} repair={repair} onChanged={onChanged} />}
        </div>
      </td>
      <td>
        {repo.commitSha && (
          <>
            <code title={repo.commitSha}>{shortSha(repo.commitSha)}</code>
            <div className="subtle">imported {relativeTime(repo.importedAt)}</div>
          </>
        )}
        <InventoryState repo={repo} onChanged={onChanged} />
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

/** Opt-in, per repository, to the bounded AI repair of builds an upgrade breaks. */
function AiRepairToggle({ repo, repair, onChanged }: { repo: Repository; repair: RepairStatus | null; onChanged: () => void }) {
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  if (!repair) return null;
  const unavailable = !repair.available && !repo.aiRepair;
  const title = unavailable
    ? "No repair provider is configured (patchproof.repair.provider)"
    : `When the upgrade breaks compilation or tests, ${repair.provider ?? "the model"} may propose small source edits: at most `
      + `${repair.maxAttempts} attempts, ${repair.timeLimitMinutes} min and ${repair.maxChangedLines} changed lines. `
      + "PatchProof reruns the build; test or security changes keep the PR a draft.";
  const change = async (enabled: boolean) => {
    setSaving(true);
    setError(null);
    try {
      await api.setAiRepair(repo.id, enabled);
      onChanged();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setSaving(false);
    }
  };
  return (
    <label className="inline-toggle" title={title}>
      <input type="checkbox" checked={repo.aiRepair} disabled={saving || unavailable}
        onChange={(e) => change(e.target.checked)} />
      AI repair
      {error && <span className="fail-fg"> · {error}</span>}
    </label>
  );
}

/** What PatchProof's own inventory job is doing (GitHub App repositories), or that a CI upload is awaited. */
function InventoryState({ repo, onChanged }: { repo: Repository; onChanged: () => void }) {
  // A good inventory only needs words when it leaves something out.
  const note = repo.inventoryNote?.match(/(not covered: .*|Not every version .*)$/i)?.[1];
  switch (repo.inventoryStatus) {
    case "QUEUED":
    case "RESOLVING":
      return (
        <div className="subtle row" style={{ gap: 4 }}>
          <CircleNotch className="spin" aria-hidden /> {repo.inventoryStatus === "QUEUED" ? "Inventory queued" : "Resolving dependencies…"}
        </div>
      );
    case "FAILED":
    case "UNSUPPORTED":
      return (
        <div className="inv-note">
          <span className={`badge ${repo.inventoryStatus === "FAILED" ? "fail" : "outline"}`}>
            {repo.inventoryStatus === "FAILED" ? "Inventory failed" : "Not supported"}
          </span>
          {repo.inventoryNote && <div className="subtle">{repo.inventoryNote}</div>}
          {!repo.removedAt && <RecheckButton repo={repo} onQueued={onChanged} />}
        </div>
      );
    default:
      return (
        <div className="inv-note">
          {!repo.commitSha && <span className="subtle">No inventory yet</span>}
          {note && <div className="subtle">{note}</div>}
          {repo.source === "MANUAL" && !repo.removedAt && (
            <RecheckButton repo={repo} onQueued={onChanged} label={repo.commitSha ? "Check again" : "Take inventory"} />
          )}
        </div>
      );
  }
}

/** Takes a repository's inventory again at its current head (after a fix or a project-folder change). */
function RecheckButton({ repo, onQueued, label = "Check again" }: { repo: Repository; onQueued: () => void; label?: string }) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const recheck = async () => {
    setBusy(true);
    setError(null);
    try {
      await api.refreshInventory(repo.id);
      onQueued();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <div>
      <button className="link-btn" onClick={recheck} disabled={busy} aria-label={`${label}: ${repo.fullName}`}>
        {busy ? "Queuing…" : label}
      </button>
      {error && <div className="subtle" role="alert">{error}</div>}
    </div>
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
  const [cloneUrl, setCloneUrl] = useState("");
  const [buildCommand, setBuildCommand] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [token, setToken] = useState<{ repo: string; token: string } | null>(null);
  const [copied, setCopied] = useState(false);

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      const res = await api.registerRepository({
        fullName: fullName.trim(),
        defaultBranch: branch.trim(),
        cloneUrl: cloneUrl.trim() || undefined,
        buildCommand: buildCommand.trim() || undefined,
      });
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
                <strong>{token.repo}</strong> registered. Use "Take inventory" below to read its dependencies now, or let your CI report
                new commits: store this ingest token as the CI secret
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
            <label className="field" style={{ flex: "1 1 260px" }}>
              Clone URL <span className="field-help">(optional)</span>
              <input type="text" placeholder="https://github.com/owner/name.git" value={cloneUrl}
                onChange={(e) => setCloneUrl(e.target.value)} aria-describedby="clone-help" />
              <span id="clone-help" className="field-help">Defaults to the GitHub URL. No credentials in the URL.</span>
            </label>
            <label className="field" style={{ flex: "1 1 220px" }}>
              Build command <span className="field-help">(optional)</span>
              <input type="text" placeholder="Chosen by project type" value={buildCommand}
                onChange={(e) => setBuildCommand(e.target.value)} aria-describedby="build-help" />
              <span id="build-help" className="field-help">For example mvn -B verify, or npm run test:ci. Runs in an isolated container, no shell.</span>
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
