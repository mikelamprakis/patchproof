import { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { CheckCircle, CircleNotch, Key, Sparkle, XCircle } from "@phosphor-icons/react";
import { api, type RepairProvider, type RepairSettingsUpdate, type RepairSettingsView, type RepairTest } from "../api";
import { ErrorAlert, SkeletonRows } from "../components/ui";

const PROVIDERS: { id: RepairProvider; label: string }[] = [
  { id: "none", label: "Off" },
  { id: "anthropic", label: "Claude" },
  { id: "openai", label: "OpenAI-compatible" },
];

/** Servers that speak the OpenAI API, to fill in the address. "" is OpenAI itself. */
const SERVERS = [
  { label: "OpenAI", url: "" },
  { label: "OpenRouter", url: "https://openrouter.ai/api/v1" },
  { label: "Gemini", url: "https://generativelanguage.googleapis.com/v1beta/openai" },
  { label: "Ollama on this machine", url: "http://localhost:11434/v1" },
];

type Draft = {
  provider: RepairProvider;
  model: string;
  baseUrl: string;
  effort: string;
  maxAttempts: number;
  timeLimitMinutes: number;
  maxChangedLines: number;
};

/** Which model repairs builds an upgrade broke, its key and its limits. Repositories opt in on their own page. */
export function AiRepairPage() {
  const [view, setView] = useState<RepairSettingsView | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);

  useEffect(() => {
    api.repairSettings().then(setView).catch((e) => setLoadError(e instanceof Error ? e.message : String(e)));
  }, []);

  return (
    <>
      <div className="page-head">
        <div>
          <h1>AI repair</h1>
          <p className="muted">
            When an upgrade breaks a build, a model can propose a small code fix. PatchProof checks every edit and
            reruns your build itself.
          </p>
        </div>
      </div>
      {loadError && <ErrorAlert message={loadError} />}
      {!view && !loadError && <section className="card"><SkeletonRows /></section>}
      {view && <Settings view={view} onSaved={setView} />}
    </>
  );
}

function Settings({ view, onSaved }: { view: RepairSettingsView; onSaved: (v: RepairSettingsView) => void }) {
  const initial = (v: RepairSettingsView): Draft => ({
    provider: v.settings.provider === "recorded" ? "none" : v.settings.provider,
    model: v.settings.model,
    baseUrl: v.settings.baseUrl,
    effort: v.settings.effort || "high",
    maxAttempts: v.settings.maxAttempts,
    timeLimitMinutes: v.settings.timeLimitMinutes,
    maxChangedLines: v.settings.maxChangedLines,
  });
  const [draft, setDraft] = useState<Draft>(() => initial(view));
  const [newKey, setNewKey] = useState("");
  const [replacing, setReplacing] = useState(false);
  const [removing, setRemoving] = useState(false);
  const [saving, setSaving] = useState(false);
  const [saved, setSaved] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [testing, setTesting] = useState(false);
  const [test, setTest] = useState<RepairTest | null>(null);

  const readOnly = !view.editable;
  const set = (patch: Partial<Draft>) => {
    setDraft((d) => ({ ...d, ...patch }));
    setSaved(false);
    setTest(null);
  };
  const old = view.settings;
  // A saved key only goes to the server it was entered for (the backend enforces the same rule).
  const targetChanged = draft.provider !== old.provider || (draft.provider === "openai" && draft.baseUrl.trim() !== old.baseUrl);
  const keyKept = view.keySaved && !removing && !replacing && !targetChanged;
  const keyLost = view.keySaved && targetChanged && !newKey.trim();

  const update = (): RepairSettingsUpdate => ({
    provider: draft.provider,
    model: draft.model.trim() || null,
    baseUrl: draft.provider === "openai" ? draft.baseUrl.trim() || null : null,
    effort: draft.provider === "anthropic" ? draft.effort : null,
    apiKey: newKey.trim() ? newKey.trim() : removing ? "" : null,
    maxAttempts: draft.maxAttempts,
    timeLimitMinutes: draft.timeLimitMinutes,
    maxChangedLines: draft.maxChangedLines,
  });

  const save = async (e: React.FormEvent) => {
    e.preventDefault();
    setSaving(true);
    setError(null);
    try {
      const v = await api.saveRepairSettings(update());
      onSaved(v);
      setDraft(initial(v));
      setNewKey("");
      setReplacing(false);
      setRemoving(false);
      setSaved(true);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setSaving(false);
    }
  };

  const runTest = async () => {
    setTesting(true);
    setTest(null);
    setError(null);
    try {
      setTest(await api.testRepair(update()));
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setTesting(false);
    }
  };

  const paid = draft.provider === "anthropic" || (draft.provider === "openai" && !/^https?:\/\/(localhost|127\.0\.0\.1|\[::1\]|host\.docker\.internal)[:/]/.test(draft.baseUrl.trim()));

  return (
    <div className="stack">
      <section className="card" aria-labelledby="state-h">
        <div className="card-body row" style={{ justifyContent: "space-between", gap: 12 }}>
          <div className="row" style={{ gap: 10 }}>
            <Sparkle size={22} aria-hidden className={view.available ? "ok-fg" : undefined} />
            <div>
              <h2 id="state-h" style={{ margin: 0, fontSize: 16 }}>{view.available ? "AI repair is on" : "AI repair is off"}</h2>
              <div className="subtle">
                {view.available
                  ? `Uses ${view.provider}${view.source === "config" ? ", set in the configuration file" : ""}.`
                  : "Choose a model below to turn it on."}
              </div>
            </div>
          </div>
          {view.available && (
            <Link className="btn btn-sm" to="/">Choose repositories</Link>
          )}
        </div>
        {view.problem && <div className="card-body" style={{ paddingTop: 0 }}><ErrorAlert message={view.problem} /></div>}
      </section>

      {readOnly && (
        <div className="alert info" role="note">
          {view.source === "config"
            ? "These settings come from the configuration file (patchproof.repair), which takes precedence. Change them there and restart PatchProof."
            : "PatchProof has no data folder (patchproof.data-dir) to store settings in."}
        </div>
      )}

      <form className="card" onSubmit={save} aria-labelledby="model-h">
        <div className="card-head"><h2 id="model-h">Model</h2></div>
        <fieldset className="card-body stack" disabled={readOnly} style={{ border: 0, margin: 0, minWidth: 0 }}>
          <div className="field">
            <span id="provider-label">Provider</span>
            <div className="segmented" role="group" aria-labelledby="provider-label">
              {PROVIDERS.map((p) => (
                <button key={p.id} type="button" aria-pressed={draft.provider === p.id} onClick={() => set({ provider: p.id })}>
                  {p.label}
                </button>
              ))}
            </div>
            <span className="field-help">
              {draft.provider === "none" && "No model is used. Builds an upgrade breaks open as draft pull requests."}
              {draft.provider === "anthropic" && "Claude through Anthropic's API."}
              {draft.provider === "openai" && "OpenAI, a gateway such as OpenRouter, Gemini, or a model on your own machine such as Ollama. The model must support tool calling."}
            </span>
          </div>

          {draft.provider === "openai" && (
            <div className="field">
              <label htmlFor="base-url">Server address</label>
              <input id="base-url" type="url" className="mono" value={draft.baseUrl} placeholder="https://api.openai.com/v1"
                onChange={(e) => set({ baseUrl: e.target.value })} aria-describedby="base-help" />
              <div className="presets" aria-label="Fill in a known server">
                {SERVERS.map((s) => (
                  <button key={s.label} type="button" className="btn btn-sm" aria-pressed={draft.baseUrl === s.url}
                    onClick={() => set({ baseUrl: s.url })}>{s.label}</button>
                ))}
              </div>
              <span id="base-help" className="field-help">Empty means OpenAI. PatchProof in Docker reaches this machine at host.docker.internal.</span>
            </div>
          )}

          {draft.provider !== "none" && (
            <div className="settings-grid">
              <label className="field">
                Model
                <input type="text" className="mono" value={draft.model} required={draft.provider === "openai"}
                  placeholder={draft.provider === "anthropic" ? "claude-opus-5-5" : "e.g. gpt-5.2 or qwen3-coder"}
                  onChange={(e) => set({ model: e.target.value })} aria-describedby="model-help" />
                <span id="model-help" className="field-help">
                  {draft.provider === "anthropic" ? "Empty uses claude-opus-5-5." : "The model name the server expects."}
                </span>
              </label>
              {draft.provider === "anthropic" && (
                <label className="field">
                  Effort
                  <select value={draft.effort} onChange={(e) => set({ effort: e.target.value })} aria-describedby="effort-help">
                    {view.efforts.map((x) => <option key={x} value={x}>{x}</option>)}
                  </select>
                  <span id="effort-help" className="field-help">How hard the model thinks. Higher is slower and costs more.</span>
                </label>
              )}
            </div>
          )}

          {draft.provider !== "none" && (
            <div className="field">
              <span id="key-label" className="row" style={{ gap: 6 }}><Key size={16} aria-hidden /> API key</span>
              {keyKept ? (
                <div className="key-saved">
                  <span className="badge ok">Key saved</span>
                  <span className="subtle">It is never shown again.</span>
                  {!readOnly && (
                    <>
                      <button type="button" className="btn btn-sm" onClick={() => setReplacing(true)}>Replace</button>
                      <button type="button" className="btn btn-sm" onClick={() => { setRemoving(true); setSaved(false); }}>Remove</button>
                    </>
                  )}
                </div>
              ) : (
                <>
                  <input type="password" className="mono" value={newKey} autoComplete="off" spellCheck={false}
                    aria-labelledby="key-label" aria-describedby="key-help"
                    placeholder={removing ? "The saved key is removed when you save" : "Paste the key"}
                    onChange={(e) => { setNewKey(e.target.value); setSaved(false); setTest(null); }} />
                  <span id="key-help" className="field-help">
                    {keyLost && <strong>The saved key is removed when you save, because it was entered for another provider or server. </strong>}
                    {draft.provider === "anthropic"
                      ? "Empty uses ANTHROPIC_API_KEY or an `ant auth login` sign-in on the machine that runs PatchProof. "
                      : "Not needed for a model on your own machine. "}
                    Stored on this server, readable by its owner only, and sent only to this provider.
                  </span>
                  {(replacing || removing) && (
                    <button type="button" className="link-btn" style={{ alignSelf: "flex-start" }}
                      onClick={() => { setReplacing(false); setRemoving(false); setNewKey(""); }}>Keep the saved key</button>
                  )}
                </>
              )}
            </div>
          )}

          {draft.provider !== "none" && (
            <fieldset className="field" style={{ border: 0, padding: 0, margin: 0 }}>
              <legend style={{ marginBottom: 6 }}>Limits per repair</legend>
              <div className="settings-grid">
                <label className="field">
                  <span>Attempts <span className="field-help">(1–5)</span></span>
                  <input type="number" min={1} max={5} required value={draft.maxAttempts}
                    onChange={(e) => set({ maxAttempts: Number(e.target.value) })} />
                </label>
                <label className="field">
                  <span>Minutes <span className="field-help">(1–60, rebuilds included)</span></span>
                  <input type="number" min={1} max={60} required value={draft.timeLimitMinutes}
                    onChange={(e) => set({ timeLimitMinutes: Number(e.target.value) })} />
                </label>
                <label className="field">
                  <span>Changed lines <span className="field-help">(1–300)</span></span>
                  <input type="number" min={1} max={300} required value={draft.maxChangedLines}
                    onChange={(e) => set({ maxChangedLines: Number(e.target.value) })} />
                </label>
              </div>
            </fieldset>
          )}

          {draft.provider !== "none" && (
            <div className="alert info" role="note">
              <div>
                {paid
                  ? "Each repair is a paid request to this provider, and the files the model reads, the build errors and the upgrade diff are sent to it. "
                  : "The model runs on your own machine: nothing leaves it. Small local models fix less. "}
                It only runs for repositories you turn it on for, when an upgrade breaks their build.
              </div>
            </div>
          )}

          {error && <ErrorAlert message={error} />}
          {test && (
            <div className={`alert ${test.ok ? "success" : "error"}`} role="status">
              {test.ok ? <CheckCircle size={18} weight="fill" aria-hidden /> : <XCircle size={18} weight="fill" aria-hidden />}
              <div className="wrap-anywhere">
                {test.ok
                  ? `Connected to ${test.provider} in ${(test.millis / 1000).toFixed(1)} s. It answered: “${test.reply || "(empty)"}”.`
                  : `${test.provider}: ${test.error}`}
              </div>
            </div>
          )}

          {!readOnly && (
            <div className="row">
              <button className="btn btn-primary" type="submit" disabled={saving}>{saving ? "Saving…" : "Save"}</button>
              {draft.provider !== "none" && (
                <button className="btn" type="button" onClick={runTest} disabled={testing}>
                  {testing ? <><CircleNotch className="spin" aria-hidden /> Testing…</> : "Test connection"}
                </button>
              )}
              {draft.provider !== "none" && paid && <span className="subtle">The test sends one short, paid request.</span>}
              {saved && <span className="row ok-fg" role="status" style={{ gap: 4 }}><CheckCircle weight="fill" aria-hidden /> Saved. It takes effect for the next repair.</span>}
            </div>
          )}
        </fieldset>
      </form>

      <section className="card" aria-labelledby="how-h">
        <div className="card-head"><h2 id="how-h">How it works</h2></div>
        <div className="card-body">
          <ol className="muted" style={{ margin: 0, paddingLeft: 20, display: "grid", gap: 6, fontSize: 14 }}>
            <li>Turn on <strong>AI repair</strong> for a repository on the <Link to="/">Repositories</Link> page.</li>
            <li>When an upgrade breaks its build or tests, the model gets the errors, the upgrade diff and the failing files.</li>
            <li>It can only read files and replace text in source files. Build, CI and secret files are off limits; changed tests or security code keep the PR a draft for review.</li>
            <li>PatchProof reruns your build. If it passes, the fix is its own commit in the PR; if not, the edits are discarded.</li>
            <li>The run page shows each attempt and its full conversation.</li>
          </ol>
        </div>
      </section>
    </div>
  );
}
