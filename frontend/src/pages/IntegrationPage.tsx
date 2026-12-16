import { useState, type FormEvent, type ReactNode } from "react";
import { Link } from "react-router-dom";
import { ArrowSquareOut, DownloadSimple, Pause, PencilSimple, Play, PlugsConnected, Plus, Terminal, Trash, Warning, X } from "@phosphor-icons/react";
import {
  api, type ExpectationOp, type IntegrationRun, type IntegrationSettings, type IntegrationSetup, type Repository,
} from "../api";
import { IntegrationResultView, IntegrationStatusBadge } from "../components/IntegrationResult";
import { ErrorAlert, SkeletonRows, relativeTime, useLoad } from "../components/ui";

const active = (r: { status: string }) => r.status === "QUEUED" || r.status === "RUNNING";

/** Which services are tested together, the handshakes between them, and what a failure means for the PR. */
export function IntegrationPage() {
  const { data: setups, error, refresh } = useLoad(api.integrationSetups, []);
  const { data: repos } = useLoad(api.repositories, []);
  const { data: docker } = useLoad(api.integrationStatus, []);
  const [editing, setEditing] = useState<IntegrationSetup | "new" | null>(null);

  const saved = async () => {
    setEditing(null);
    await refresh();
  };

  return (
    <>
      <div className="page-head">
        <div style={{ maxWidth: "72ch" }}>
          <h1>Integration tests</h1>
          <p className="muted">
            Run an upgraded service together with the current versions of the services it talks to, and check that
            they still understand each other before the pull request is marked ready.
          </p>
        </div>
        {editing === null && (
          <button className="btn btn-primary" onClick={() => setEditing("new")}>
            <Plus size={18} aria-hidden /> New test setup
          </button>
        )}
      </div>

      {docker && !docker.available && (editing !== null || setups?.some((s) => s.environment === "CONTAINERS")) && (
        <div className="alert warn-soft" role="status" style={{ marginBottom: 16 }}>
          <Warning size={18} aria-hidden />
          <div>{docker.reason} Tests in containers cannot run until it is available, and required ones keep pull requests in draft. Tests in your CI are not affected.</div>
        </div>
      )}

      {editing !== null && repos && (
        <SetupForm key={editing === "new" ? "new" : editing.id} setup={editing === "new" ? null : editing} repos={repos}
          onSaved={saved} onCancel={() => setEditing(null)} />
      )}

      {error && <ErrorAlert message={error} onRetry={refresh} />}
      {!setups && !error && <section className="card"><SkeletonRows rows={3} /></section>}
      {setups && setups.length === 0 && editing === null && (
        <section className="card empty">
          <PlugsConnected size={32} aria-hidden />
          <p>
            No test setups yet. Pick the services that work together, then add a handshake: a request to one of
            them, and the answer you expect.
          </p>
          <button className="btn" onClick={() => setEditing("new")}><Plus size={18} aria-hidden /> New test setup</button>
        </section>
      )}
      <div className="stack">
        {setups?.filter((s) => editing === null || editing === "new" || editing.id !== s.id).map((s) => (
          <SetupCard key={`${s.id}-${s.version}`} setup={s} repos={repos ?? []} onEdit={() => { setEditing(s); window.scrollTo({ top: 0 }); }} onChanged={refresh} />
        ))}
      </div>
    </>
  );
}

function SetupCard({ setup: s, repos, onEdit, onChanged }: {
  setup: IntegrationSetup; repos: Repository[]; onEdit: () => void; onChanged: () => void;
}) {
  const [busy, setBusy] = useState<"run" | "toggle" | "delete" | null>(null);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [actionError, setActionError] = useState<string | null>(null);
  const [started, setStarted] = useState(0);
  const { data: runs, error } = useLoad(() => api.integrationRuns(s.id), [s.id, started], (list) => list.some(active));
  const last = runs?.[0] ?? null;

  const act = async (kind: "run" | "toggle" | "delete", action: () => Promise<unknown>) => {
    setBusy(kind);
    setActionError(null);
    try {
      await action();
    } catch (e) {
      setActionError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(null);
    }
  };
  const test = () => act("run", async () => {
    await api.testIntegrationSetup(s.id);
    setStarted((n) => n + 1);
  });
  const toggle = () => act("toggle", async () => {
    await api.enableIntegrationSetup(s.id, !s.enabled);
    onChanged();
  });
  const remove = () => act("delete", async () => {
    await api.deleteIntegrationSetup(s.id);
    onChanged();
  });
  const repoName = (id: number) => repos.find((r) => r.id === id)?.fullName ?? `#${id}`;
  const c = s.config;

  return (
    <section className="card" aria-labelledby={`setup-${s.id}`}>
      <div className="card-head">
        <div className="row" style={{ gap: 10 }}>
          <h2 id={`setup-${s.id}`} className="wrap-anywhere">{s.name}</h2>
          <span className={`badge ${s.required ? "info" : "outline"}`}>{s.required ? "Blocks the PR" : "Warning only"}</span>
          {!s.enabled && <span className="badge warn"><Pause aria-hidden weight="fill" /> Paused</span>}
        </div>
        <div className="row">
          <button className="btn btn-sm" onClick={test} disabled={busy !== null || (last !== null && last.attemptId === null && active(last))}>
            <Play size={16} weight="fill" aria-hidden /> {busy === "run" ? "Starting…" : "Test now"}
          </button>
          <button className="btn btn-sm" onClick={toggle} disabled={busy !== null}>
            {s.enabled ? <><Pause size={16} aria-hidden /> Pause</> : <><Play size={16} aria-hidden /> Resume</>}
          </button>
          <button className="btn btn-sm" onClick={onEdit} disabled={busy !== null}>
            <PencilSimple size={16} aria-hidden /> Edit
          </button>
          {confirmDelete ? (
            <>
              <button className="btn btn-sm btn-danger" onClick={remove} disabled={busy !== null}>
                {busy === "delete" ? "Deleting…" : "Delete setup"}
              </button>
              <button className="btn btn-sm btn-ghost" onClick={() => setConfirmDelete(false)}>Keep</button>
            </>
          ) : (
            <button className="btn btn-sm btn-ghost" onClick={() => setConfirmDelete(true)} aria-label={`Delete ${s.name}`}>
              <Trash size={16} aria-hidden />
            </button>
          )}
        </div>
      </div>
      <div className="card-body stack" style={{ gap: 12 }}>
        {(actionError || error) && <ErrorAlert message={actionError ?? error ?? ""} />}
        <dl className="dl trigger-dl">
          <dt>Services</dt>
          <dd>
            {c.services.map((x) => (
              <div key={x.name} className="wrap-anywhere"><code>{x.name}</code> <span className="subtle">{repoName(x.repositoryId)}{x.port !== null && `, port ${x.port}`}</span></div>
            ))}
            {c.dependencies.map((x) => (
              <div key={x.name} className="wrap-anywhere"><code>{x.name}</code> <span className="subtle">{x.image}, port {x.port}</span></div>
            ))}
          </dd>
          <dt>Runs in</dt>
          <dd className="wrap-anywhere">{c.ci ? <>Your CI: <code>{c.ci.workflow}</code> <span className="subtle">in {repoName(c.ci.repositoryId)}</span></> : "Containers"}</dd>
          <dt>Handshakes</dt>
          <dd>{c.handshakes.length ? c.handshakes.map((h) => h.name).join(", ") : "None"}</dd>
          {c.suite && <><dt>Test command</dt><dd className="wrap-anywhere"><code>{c.suite.command}</code> <span className="subtle">in {repoName(c.suite.repositoryId)}</span></dd></>}
          <dt>When</dt>
          <dd>{s.enabled ? "For every upgrade of these services, after its own build passes" : "Paused: upgrades are not tested"}</dd>
        </dl>
        {last ? <LastRun run={last} ci={c.ci !== null} /> : runs && <p className="subtle">Not tested yet. <strong>Test now</strong> runs the current versions, without an upgrade.</p>}
        {runs && runs.length > 1 && (
          <details className="excerpt">
            <summary>Earlier tests ({runs.length - 1})</summary>
            <ul className="run-history">
              {runs.slice(1).map((r) => (
                <li key={r.id}><IntegrationStatusBadge status={r.status} /> <RunLabel run={r} /></li>
              ))}
            </ul>
          </details>
        )}
      </div>
    </section>
  );
}

function RunLabel({ run: r }: { run: IntegrationRun }) {
  return (
    <span className="subtle">
      {r.scanRunId
        ? <>Upgrade of {r.upgradedRepository} in <Link to={`/scans/${r.scanRunId}`}>run #{r.scanRunId}</Link></>
        : "Current versions"}
      {" · "}{relativeTime(r.createdAt)}
    </span>
  );
}

function LastRun({ run, ci }: { run: IntegrationRun; ci: boolean }) {
  return (
    <div className="last-run" aria-live="polite">
      <div className="row" style={{ justifyContent: "space-between" }}>
        <span className="row"><IntegrationStatusBadge status={run.status} /> <RunLabel run={run} /></span>
        {run.startedAt && (
          <a className="btn btn-sm btn-ghost" href={`/api/integration/runs/${run.id}/log`} target="_blank" rel="noreferrer">
            <Terminal size={16} aria-hidden /> Log
          </a>
        )}
      </div>
      {run.status === "RUNNING" && (run.ciUrl
        ? <p className="subtle">Waiting for your workflow. <a href={run.ciUrl} target="_blank" rel="noreferrer">Follow it on GitHub <ArrowSquareOut size={14} aria-hidden /></a></p>
        : <p className="subtle">{ci ? "Starting your workflow." : "Building the current versions if needed, starting the containers, then making the handshakes."}</p>)}
      {run.result && <IntegrationResultView result={run.result} heading={false} />}
    </div>
  );
}

// --- form ------------------------------------------------------------------------------------------------------

let nextKey = 1;
const key = () => nextKey++;

type ServiceDraft = { key: number; name: string; repositoryId: string; port: string; healthPath: string; env: string; artifact: string };
type DependencyDraft = { key: number; name: string; image: string; port: string; env: string };
type ExpectationDraft = { key: number; path: string; op: ExpectationOp; value: string };
type HandshakeDraft = {
  key: number; name: string; service: string; method: string; path: string; headers: string; body: string; status: string; expectations: ExpectationDraft[];
};

const newService = (): ServiceDraft => ({ key: key(), name: "", repositoryId: "", port: "8080", healthPath: "", env: "", artifact: "" });
const newHandshake = (): HandshakeDraft => ({
  key: key(), name: "", service: "", method: "GET", path: "/", headers: "", body: "", status: "200", expectations: [],
});
const lines = (map: Record<string, string>, sep: string) => Object.entries(map ?? {}).map(([k, v]) => `${k}${sep}${v}`).join("\n");

function parseLines(text: string, sep: string, what: string): Record<string, string> {
  const out: Record<string, string> = {};
  for (const line of text.split("\n")) {
    if (!line.trim()) continue;
    const i = line.indexOf(sep);
    if (i < 1) throw new Error(`"${line.trim()}" in the ${what} should look like NAME${sep}${sep === ":" ? " " : ""}value.`);
    out[line.slice(0, i).trim()] = line.slice(i + 1).trim();
  }
  return out;
}

/** "acme/pricing-service" → "pricing-service": also the host name the other services use. */
const hostName = (fullName: string) =>
  fullName.split("/").pop()!.toLowerCase().replace(/[^a-z0-9-]+/g, "-").replace(/^[^a-z]+/, "").slice(0, 31);

function SetupForm({ setup, repos, onSaved, onCancel }: {
  setup: IntegrationSetup | null; repos: Repository[]; onSaved: () => void; onCancel: () => void;
}) {
  const c = setup?.config;
  const [name, setName] = useState(setup?.name ?? "");
  const [required, setRequired] = useState(setup?.required ?? true);
  const [services, setServices] = useState<ServiceDraft[]>(() => c ? c.services.map((s) => ({
    key: key(), name: s.name, repositoryId: String(s.repositoryId), port: String(s.port ?? 8080), healthPath: s.healthPath ?? "",
    env: lines(s.env, "="), artifact: s.artifact ?? "",
  })) : [newService(), newService()]);
  const [dependencies, setDependencies] = useState<DependencyDraft[]>(() => c ? c.dependencies.map((d) => ({
    key: key(), name: d.name, image: d.image, port: String(d.port), env: lines(d.env, "="),
  })) : []);
  const [handshakes, setHandshakes] = useState<HandshakeDraft[]>(() => c ? c.handshakes.map((h) => ({
    key: key(), name: h.name, service: h.service, method: h.method, path: h.path, headers: lines(h.headers, ": "), body: h.body ?? "",
    status: String(h.expectedStatus), expectations: h.expectations.map((e) => ({ key: key(), path: e.path, op: e.op, value: e.value ?? "" })),
  })) : [newHandshake()]);
  const [suiteCommand, setSuiteCommand] = useState(c?.suite?.command ?? "");
  const [suiteRepo, setSuiteRepo] = useState(c?.suite ? String(c.suite.repositoryId) : "");
  const [internet, setInternet] = useState(c?.allowInternet ?? false);
  const [startup, setStartup] = useState(String(c?.startupSeconds ?? 90));
  const [where, setWhere] = useState<"CONTAINERS" | "CI">(setup?.environment ?? "CONTAINERS");
  const [ciRepo, setCiRepo] = useState(c?.ci ? String(c.ci.repositoryId) : "");
  const [workflow, setWorkflow] = useState(c?.ci?.workflow ?? "patchproof-integration.yml");
  const [ciRef, setCiRef] = useState(c?.ci?.ref ?? "");
  const [ciTimeout, setCiTimeout] = useState(String(c?.ci?.timeoutMinutes ?? 30));
  const [compare, setCompare] = useState(c?.ci?.compare ?? true);
  const ci = where === "CI";
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const choices = repos.filter((r) => !r.removedAt);
  const serviceNames = services.map((s) => s.name.trim()).filter(Boolean);

  const change = <T extends { key: number }>(set: (f: (l: T[]) => T[]) => void, k: number, patch: Partial<T>) =>
    set((l) => l.map((x) => (x.key === k ? { ...x, ...patch } : x)));
  const drop = <T extends { key: number }>(set: (f: (l: T[]) => T[]) => void, k: number) => set((l) => l.filter((x) => x.key !== k));

  /** Renaming a service keeps its handshakes pointing at it. */
  const renameService = (s: ServiceDraft, value: string, patch: Partial<ServiceDraft> = {}) => {
    change(setServices, s.key, { ...patch, name: value });
    if (s.name) setHandshakes((l) => l.map((h) => (h.service === s.name ? { ...h, service: value } : h)));
  };
  const pickRepo = (s: ServiceDraft, id: string) => {
    const before = choices.find((r) => String(r.id) === s.repositoryId);
    const repo = choices.find((r) => String(r.id) === id);
    const untouched = !s.name || (before && s.name === hostName(before.fullName));
    if (repo && untouched) renameService(s, hostName(repo.fullName), { repositoryId: id });
    else change(setServices, s.key, { repositoryId: id });
  };

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setError(null);
    let settings: IntegrationSettings;
    try {
      settings = {
        name: name.trim(),
        enabled: setup?.enabled ?? true,
        required,
        config: {
          services: services.map((s) => ({
            name: s.name.trim(), repositoryId: Number(s.repositoryId), port: ci ? null : Number(s.port), healthPath: ci ? null : s.healthPath.trim() || null,
            env: ci ? {} : parseLines(s.env, "=", `environment of ${s.name}`), artifact: ci ? null : s.artifact.trim() || null,
          })),
          dependencies: ci ? [] : dependencies.map((d) => ({
            name: d.name.trim(), image: d.image.trim(), port: Number(d.port), env: parseLines(d.env, "=", `environment of ${d.name}`),
          })),
          handshakes: handshakes.map((h) => ({
            name: h.name.trim(), service: h.service, method: h.method, path: h.path.trim(), headers: parseLines(h.headers, ":", `headers of ${h.name}`),
            body: h.body.trim() ? h.body : null, expectedStatus: Number(h.status),
            expectations: h.expectations.map((x) => ({ path: x.path.trim(), op: x.op, value: x.op === "EXISTS" ? null : x.value })),
          })),
          suite: !ci && suiteCommand.trim() ? { repositoryId: Number(suiteRepo), command: suiteCommand.trim() } : null,
          allowInternet: ci ? null : internet,
          startupSeconds: ci ? null : Number(startup),
          ci: ci ? {
            repositoryId: Number(ciRepo), workflow: workflow.trim(), ref: ciRef.trim() || null, timeoutMinutes: Number(ciTimeout), compare,
          } : null,
        },
      };
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
      return;
    }
    setSaving(true);
    try {
      if (setup) await api.updateIntegrationSetup(setup.id, settings);
      else await api.createIntegrationSetup(settings);
      onSaved();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
      setSaving(false);
    }
  };

  return (
    <section className="card" aria-labelledby="setup-form-title" style={{ marginBottom: 16 }}>
      <div className="card-head"><h2 id="setup-form-title">{setup ? `Edit ${setup.name}` : "New test setup"}</h2></div>
      <form className="card-body stack setup-form" onSubmit={submit}>
        <div className="form-grid">
          <label className="field">
            Name
            <input type="text" value={name} onChange={(e) => setName(e.target.value)} required maxLength={80} placeholder="Shop checkout" />
          </label>
          <div className="field">
            <span id="where-label">Where the services run</span>
            <div className="segmented" role="group" aria-labelledby="where-label">
              <button type="button" aria-pressed={!ci} onClick={() => setWhere("CONTAINERS")}>Containers</button>
              <button type="button" aria-pressed={ci} onClick={() => setWhere("CI")}>Your CI</button>
            </div>
            <span className="field-help">
              {ci ? "PatchProof starts your GitHub Actions workflow. It builds or deploys the services your way."
                : "PatchProof starts them in a private network, tests them, and removes them."}
            </span>
          </div>
        </div>

        {ci && (
          <fieldset className="form-section">
            <legend>Workflow</legend>
            <div className="item-grid">
              <label className="field wide">
                Repository with the workflow
                <select value={ciRepo} onChange={(e) => setCiRepo(e.target.value)} required>
                  <option value="" disabled>Pick a repository</option>
                  {choices.map((r) => <option key={r.id} value={r.id}>{r.fullName}</option>)}
                </select>
              </label>
              <label className="field wide">
                Workflow file
                <input type="text" className="mono" value={workflow} onChange={(e) => setWorkflow(e.target.value)} required />
              </label>
              <label className="field wide">
                Branch
                <input type="text" className="mono" value={ciRef} onChange={(e) => setCiRef(e.target.value)} placeholder="Default branch" />
              </label>
              <label className="field wide">
                Minutes the workflow may take
                <input type="number" min={1} max={180} value={ciTimeout} onChange={(e) => setCiTimeout(e.target.value)} required />
              </label>
              <label className="radio check full">
                <input type="checkbox" checked={compare} onChange={(e) => setCompare(e.target.checked)} />
                <span>
                  Repeat a failed test without the upgrade
                  <span className="field-help">Shows whether the upgrade is the cause. Uses a second workflow run.</span>
                </span>
              </label>
            </div>
            <div className="ci-start">
              <strong>New to this? Start from our workflow</strong>
              <ol>
                <li>Save the workflow in <code>.github/workflows/</code> and the helper script in <code>.github/</code>, on the default branch.</li>
                <li>Change the steps marked "yours" to the way your services are built and started.</li>
                <li>Give the PatchProof GitHub App the permission Actions (read and write).</li>
              </ol>
              <div className="row">
                <a className="btn btn-sm" href="/ci/patchproof-integration.yml" download><DownloadSimple size={16} aria-hidden /> Workflow</a>
                <a className="btn btn-sm" href="/ci/patchproof.py" download><DownloadSimple size={16} aria-hidden /> Helper script</a>
              </div>
            </div>
          </fieldset>
        )}

        <FormSection title="Services" help={ci
          ? "The repositories this test is about. PatchProof tells the workflow the exact commit of each: the upgraded one, and the current commit of the others."
          : "Your own services. The upgraded one runs the new build; the others run the current version of their default branch. They reach each other by name, for example http://pricing:8080."}
          add="Add service" onAdd={() => setServices((l) => [...l, newService()])}>
          {services.map((s, i) => (
            <Item key={s.key} title={s.name || `Service ${i + 1}`} onRemove={services.length > 1 ? () => drop(setServices, s.key) : undefined}>
              <div className="item-grid">
                <label className="field wide">
                  Repository
                  <select value={s.repositoryId} onChange={(e) => pickRepo(s, e.target.value)} required>
                    <option value="" disabled>Pick a repository</option>
                    {choices.map((r) => {const other = !ci && !!r.ecosystem && r.ecosystem !== "Maven"; return <option key={r.id} value={r.id} disabled={other}>{r.fullName}{other ? " (not Java: use Your CI)" : ""}</option>;})}
                  </select>
                </label>
                <label className="field">
                  Name
                  <input type="text" className="mono" value={s.name} onChange={(e) => renameService(s, e.target.value)} required
                    pattern="[a-z][a-z0-9\-]*" title="Lowercase letters, digits and dashes" maxLength={31} placeholder="orders" />
                </label>
                {!ci && (<>
                <label className="field">
                  Port
                  <input type="number" min={1} max={65535} value={s.port} onChange={(e) => change(setServices, s.key, { port: e.target.value })} required />
                </label>
                <label className="field wide">
                  Health check path
                  <input type="text" className="mono" value={s.healthPath} onChange={(e) => change(setServices, s.key, { healthPath: e.target.value })} placeholder="/actuator/health" />
                </label>
                <label className="field wide">
                  Jar to run
                  <input type="text" className="mono" value={s.artifact} onChange={(e) => change(setServices, s.key, { artifact: e.target.value })} placeholder="Found automatically" />
                  <span className="field-help">Only needed when the build makes several runnable jars.</span>
                </label>
                <label className="field full">
                  Environment variables
                  <textarea className="mono" rows={2} value={s.env} onChange={(e) => change(setServices, s.key, { env: e.target.value })} placeholder="PRICING_URL=http://pricing:8080" />
                </label>
                </>)}
              </div>
            </Item>
          ))}
        </FormSection>

        {!ci && <FormSection title="Supporting containers" help="Ready-made images your services need, such as a database. Optional."
          add="Add container" onAdd={() => setDependencies((l) => [...l, { key: key(), name: "", image: "", port: "", env: "" }])}>
          {dependencies.map((d, i) => (
            <Item key={d.key} title={d.name || `Container ${i + 1}`} onRemove={() => drop(setDependencies, d.key)}>
              <div className="item-grid">
                <label className="field wide">
                  Image
                  <input type="text" className="mono" value={d.image} onChange={(e) => change(setDependencies, d.key, { image: e.target.value })} required placeholder="postgres:17-alpine" />
                </label>
                <label className="field">
                  Name
                  <input type="text" className="mono" value={d.name} onChange={(e) => change(setDependencies, d.key, { name: e.target.value })} required
                    pattern="[a-z][a-z0-9\-]*" title="Lowercase letters, digits and dashes" maxLength={31} placeholder="db" />
                </label>
                <label className="field">
                  Port
                  <input type="number" min={1} max={65535} value={d.port} onChange={(e) => change(setDependencies, d.key, { port: e.target.value })} required placeholder="5432" />
                </label>
                <label className="field full">
                  Environment variables
                  <textarea className="mono" rows={2} value={d.env} onChange={(e) => change(setDependencies, d.key, { env: e.target.value })} placeholder="POSTGRES_PASSWORD=test" />
                </label>
              </div>
            </Item>
          ))}
        </FormSection>}
        <p className="field-help">
          Use throwaway values in {ci ? "headers and bodies" : "environment variables and headers"}, never real passwords: every operator can see them here{ci ? ", and they are sent to your workflow" : ""}.
        </p>

        <FormSection title="Handshakes" help={`A request to one service, and the answer you expect. Call the service that depends on another one: calling orders, which then asks pricing, proves that the two still understand each other.${ci ? " Optional here: without handshakes, the workflow itself decides." : ""}`}
          add="Add handshake" onAdd={() => setHandshakes((l) => [...l, newHandshake()])}>
          {handshakes.map((h, i) => (
            <Item key={h.key} title={h.name || `Handshake ${i + 1}`} onRemove={() => drop(setHandshakes, h.key)}>
              <div className="item-grid">
                <label className="field wide">
                  Name
                  <input type="text" value={h.name} onChange={(e) => change(setHandshakes, h.key, { name: e.target.value })} required maxLength={100} placeholder="Order gets a price" />
                </label>
                <label className="field">
                  Call
                  <select value={h.service} onChange={(e) => change(setHandshakes, h.key, { service: e.target.value })} required>
                    <option value="" disabled>Pick a service</option>
                    {serviceNames.map((n) => <option key={n} value={n}>{n}</option>)}
                  </select>
                </label>
                <label className="field">
                  Method
                  <select value={h.method} onChange={(e) => change(setHandshakes, h.key, { method: e.target.value })}>
                    {["GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"].map((m) => <option key={m}>{m}</option>)}
                  </select>
                </label>
                <label className="field wide">
                  Path
                  <input type="text" className="mono" value={h.path} onChange={(e) => change(setHandshakes, h.key, { path: e.target.value })} required placeholder="/orders" />
                </label>
                <label className="field">
                  Expected status
                  <input type="number" min={100} max={599} value={h.status} onChange={(e) => change(setHandshakes, h.key, { status: e.target.value })} required />
                </label>
                {!["GET", "HEAD"].includes(h.method) && (
                  <label className="field full">
                    Body
                    <textarea className="mono" rows={3} value={h.body} onChange={(e) => change(setHandshakes, h.key, { body: e.target.value })} placeholder={'{"sku": "A1", "quantity": 2}'} />
                    <span className="field-help">Sent as JSON unless you set another Content-Type header.</span>
                  </label>
                )}
                <label className="field full">
                  Headers
                  <textarea className="mono" rows={1} value={h.headers} onChange={(e) => change(setHandshakes, h.key, { headers: e.target.value })} placeholder="X-Tenant: demo" />
                </label>
              </div>
              <Expectations list={h.expectations} onChange={(expectations) => change(setHandshakes, h.key, { expectations })} />
            </Item>
          ))}
        </FormSection>

        {!ci && <fieldset className="form-section">
          <legend>Your own test command</legend>
          <p className="field-help">
            Optional, for checks a handshake cannot express, such as Kafka or gRPC. It runs after the handshakes, with each
            service's address in a variable such as <code>ORDERS_URL</code>.
          </p>
          <div className="item-grid">
            <label className="field wide">
              Command
              <input type="text" className="mono" value={suiteCommand} onChange={(e) => setSuiteCommand(e.target.value)} placeholder="mvn -B verify -Pintegration" />
            </label>
            <label className="field wide">
              In repository
              <select value={suiteRepo} onChange={(e) => setSuiteRepo(e.target.value)} required={suiteCommand.trim() !== ""}>
                <option value="">Pick a repository</option>
                {choices.map((r) => <option key={r.id} value={r.id}>{r.fullName}</option>)}
              </select>
            </label>
          </div>
        </fieldset>}

        <fieldset className="form-section choice">
          <legend>When a test fails</legend>
          <label className="radio">
            <input type="radio" name="required" checked={required} onChange={() => setRequired(true)} />
            <span>Block the pull request: keep it a draft and fail its commit status</span>
          </label>
          <label className="radio">
            <input type="radio" name="required" checked={!required} onChange={() => setRequired(false)} />
            <span>Only warn, in the pull request, the report and the email</span>
          </label>
        </fieldset>

        {!ci && <details className="excerpt">
          <summary>Limits</summary>
          <div className="item-grid" style={{ marginTop: 8 }}>
            <label className="field wide">
              Seconds each container may take to start
              <input type="number" min={5} max={600} value={startup} onChange={(e) => setStartup(e.target.value)} required style={{ maxWidth: 140 }} />
            </label>
            <label className="radio check wide">
              <input type="checkbox" checked={internet} onChange={(e) => setInternet(e.target.checked)} />
              <span>
                Allow internet access
                <span className="field-help">Off: the containers can only reach each other.</span>
              </span>
            </label>
          </div>
        </details>}

        {error && <ErrorAlert message={error} />}
        <div className="row">
          <button type="submit" className="btn btn-primary" disabled={saving}>{saving ? "Saving…" : setup ? "Save changes" : "Create setup"}</button>
          <button type="button" className="btn btn-ghost" onClick={onCancel} disabled={saving}>Cancel</button>
        </div>
      </form>
    </section>
  );
}

function FormSection({ title, help, add, onAdd, children }: { title: string; help: string; add: string; onAdd: () => void; children: ReactNode }) {
  return (
    <fieldset className="form-section">
      <legend>{title}</legend>
      <p className="field-help">{help}</p>
      {children}
      <button type="button" className="btn btn-sm" style={{ alignSelf: "flex-start" }} onClick={onAdd}><Plus size={16} aria-hidden /> {add}</button>
    </fieldset>
  );
}

function Item({ title, onRemove, children }: { title: string; onRemove?: () => void; children: ReactNode }) {
  return (
    <div className="form-item" role="group" aria-label={title}>
      <div className="form-item-head">
        <strong className="wrap-anywhere">{title}</strong>
        {onRemove && (
          <button type="button" className="btn btn-sm btn-ghost" onClick={onRemove} aria-label={`Remove ${title}`}><Trash size={16} aria-hidden /></button>
        )}
      </div>
      {children}
    </div>
  );
}

function Expectations({ list, onChange }: { list: ExpectationDraft[]; onChange: (l: ExpectationDraft[]) => void }) {
  const set = (k: number, patch: Partial<ExpectationDraft>) => onChange(list.map((e) => (e.key === k ? { ...e, ...patch } : e)));
  return (
    <div className="expectations">
      <span className="field">Expected in the response</span>
      {list.map((e, i) => (
        <div key={e.key} className="expectation">
          <input type="text" className="mono" value={e.path} onChange={(x) => set(e.key, { path: x.target.value })}
            aria-label={`Field ${i + 1}`} placeholder="total or items[0].price" required={e.op === "EXISTS"} />
          <select value={e.op} onChange={(x) => set(e.key, { op: x.target.value as ExpectationOp })} aria-label={`Comparison ${i + 1}`}>
            <option value="EQUALS">equals</option>
            <option value="CONTAINS">contains</option>
            <option value="EXISTS">exists</option>
          </select>
          {e.op !== "EXISTS" && (
            <input type="text" className="mono" value={e.value} onChange={(x) => set(e.key, { value: x.target.value })} aria-label={`Value ${i + 1}`} placeholder="19.98" required />
          )}
          <button type="button" className="btn btn-sm btn-ghost" onClick={() => onChange(list.filter((x) => x.key !== e.key))} aria-label={`Remove expected field ${i + 1}`}>
            <X size={16} aria-hidden />
          </button>
        </div>
      ))}
      <div className="row">
        <button type="button" className="link-btn" onClick={() => onChange([...list, { key: key(), path: "", op: "EQUALS", value: "" }])}>Add expected field</button>
        {list.length > 0 && <span className="field-help">19.98 means a number; write "19.98" with quotes for text. An empty field name means the whole response.</span>}
      </div>
    </div>
  );
}
