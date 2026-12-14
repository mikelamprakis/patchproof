import { useState, type FormEvent } from "react";
import { Link, useNavigate } from "react-router-dom";
import { CalendarBlank, GitPullRequest, Lightning, Pause, PencilSimple, Play, Plus, Pulse, Trash, Warning } from "@phosphor-icons/react";
import { api, type Repository, type Trigger, type TriggerMode, type TriggerSettings } from "../api";
import { ErrorAlert, SkeletonRows, formatTime, relativeTime, useLoad } from "../components/ui";
import {
  WEEKDAYS, browserTimezone, describePoll, describeSchedule, parseCron, timezones, toCron, type Frequency,
} from "../schedule";

/** Scheduled runs and continuous checks. Both start the same workflow as "Run now" on Repositories. */
export function AutomationPage() {
  const { data: triggers, error, refresh } = useLoad(api.triggers, []);
  const { data: repos } = useLoad(api.repositories, []);
  const [editing, setEditing] = useState<Trigger | "new" | null>(null);

  const saved = async () => {
    setEditing(null);
    await refresh();
  };

  return (
    <>
      <div className="page-head">
        <div>
          <h1>Automation</h1>
          <p className="muted">
            Scheduled runs and continuous checks follow the same workflow as <strong>Run now</strong>: detect, then
            optionally prepare upgrade PRs, report and email.
          </p>
        </div>
        {editing === null && (
          <button className="btn btn-primary" onClick={() => setEditing("new")}>
            <Plus size={18} aria-hidden /> New trigger
          </button>
        )}
      </div>

      {editing !== null && (
        <TriggerForm trigger={editing === "new" ? null : editing} repos={repos ?? []} onSaved={saved}
          onCancel={() => setEditing(null)} />
      )}

      {error && <ErrorAlert message={error} onRetry={refresh} />}
      {!triggers && !error && <section className="card"><SkeletonRows rows={3} /></section>}
      {triggers && triggers.length === 0 && editing === null && (
        <section className="card empty">
          <Lightning size={32} aria-hidden />
          <p>
            No triggers yet. Add a <strong>scheduled</strong> run, for example every weekday at 06:00, or a{" "}
            <strong>continuous</strong> check that polls advisories and reacts to new commits.
          </p>
          <button className="btn" onClick={() => setEditing("new")}><Plus size={18} aria-hidden /> New trigger</button>
        </section>
      )}
      <div className="stack">
        {triggers?.filter((t) => editing === null || editing === "new" || editing.id !== t.id).map((t) => (
          <TriggerCard key={t.id} trigger={t} repos={repos ?? []} onEdit={() => setEditing(t)} onChanged={refresh} />
        ))}
      </div>
    </>
  );
}

function TriggerCard({ trigger: t, repos, onEdit, onChanged }: {
  trigger: Trigger; repos: Repository[]; onEdit: () => void; onChanged: () => void;
}) {
  const navigate = useNavigate();
  const [busy, setBusy] = useState<"run" | "toggle" | "delete" | null>(null);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [actionError, setActionError] = useState<string | null>(null);
  const { data: runs } = useLoad(() => api.scans(t.id), [t.id, t.lastRunId]);
  const lastRun = runs?.[0] ?? null;

  const act = async (kind: "run" | "toggle" | "delete", action: () => Promise<void>) => {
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
  const runNow = () => act("run", async () => {
    const { runId } = await api.runTrigger(t.id);
    navigate(`/scans/${runId}`);
  });
  const toggle = () => act("toggle", async () => {
    await api.updateTrigger(t.id, { ...settingsOf(t), enabled: !t.enabled });
    onChanged();
  });
  const remove = () => act("delete", async () => {
    await api.deleteTrigger(t.id);
    onChanged();
  });

  const group = t.repositoryIds === null
    ? "All enabled repositories"
    : t.repositoryIds.map((id) => repos.find((r) => r.id === id)?.fullName ?? `#${id}`).join(", ");

  return (
    <section className="card" aria-labelledby={`trigger-${t.id}`}>
      <div className="card-head">
        <div className="row" style={{ gap: 10 }}>
          <h2 id={`trigger-${t.id}`}>{t.name}</h2>
          {t.mode === "SCHEDULED"
            ? <span className="badge outline"><CalendarBlank aria-hidden /> Scheduled</span>
            : <span className="badge outline"><Pulse aria-hidden /> Continuous</span>}
          {!t.enabled && <span className="badge warn"><Pause aria-hidden weight="fill" /> Paused</span>}
          {t.remediate
            ? <span className="badge info"><GitPullRequest aria-hidden /> upgrade PRs</span>
            : <span className="badge outline">detection only</span>}
        </div>
        <div className="row">
          <button className="btn btn-sm" onClick={runNow} disabled={busy !== null}>
            <Play size={16} weight="fill" aria-hidden /> {busy === "run" ? "Starting…" : "Run now"}
          </button>
          <button className="btn btn-sm" onClick={toggle} disabled={busy !== null}>
            {t.enabled ? <><Pause size={16} aria-hidden /> Pause</> : <><Play size={16} aria-hidden /> Resume</>}
          </button>
          <button className="btn btn-sm" onClick={onEdit} disabled={busy !== null}>
            <PencilSimple size={16} aria-hidden /> Edit
          </button>
          {confirmDelete ? (
            <>
              <button className="btn btn-sm btn-danger" onClick={remove} disabled={busy !== null}>
                {busy === "delete" ? "Deleting…" : "Delete trigger"}
              </button>
              <button className="btn btn-sm btn-ghost" onClick={() => setConfirmDelete(false)}>Keep</button>
            </>
          ) : (
            <button className="btn btn-sm btn-ghost" onClick={() => setConfirmDelete(true)} aria-label={`Delete ${t.name}`}>
              <Trash size={16} aria-hidden />
            </button>
          )}
        </div>
      </div>
      <div className="card-body stack" style={{ gap: 12 }}>
        {actionError && <ErrorAlert message={actionError} />}
        {confirmDelete && (
          <p className="subtle" role="status" style={{ margin: 0 }}>
            Deleting the trigger keeps its past runs, reports and findings.
          </p>
        )}
        <dl className="dl trigger-dl">
          <dt>When</dt>
          <dd>
            {t.mode === "SCHEDULED"
              ? describeSchedule(t.cron, t.timezone)
              : <>Polls advisories {describePoll(t.pollMinutes)}, and checks within a minute when a repository's dependencies change. Stays quiet unless it finds something new.</>}
          </dd>
          <dt>Repositories</dt><dd>{group}</dd>
          <dt>Email</dt><dd>{t.recipients ? t.recipients.join(", ") : "The operators configured on the server"}</dd>
          <dt>Next run</dt>
          <dd>{t.enabled && t.nextRunAt
            ? <><span>{relativeTime(t.nextRunAt)}</span> <span className="subtle">({formatTime(t.nextRunAt)})</span></>
            : "Paused"}</dd>
          <dt>Last run</dt>
          <dd>
            {lastRun ? (
              <span className="row" style={{ gap: 6 }}>
                <Link to={`/scans/${lastRun.id}`}>Run #{lastRun.id}</Link>
                <span className="subtle">{lastRun.status.toLowerCase()} · {relativeTime(lastRun.requestedAt)}</span>
                {lastRun.notice && <span className="subtle">· {lastRun.notice}</span>}
              </span>
            ) : "Not run yet"}
          </dd>
        </dl>
        {t.lastNote && (
          <div className="alert warn-soft" role="status">
            <Warning size={18} aria-hidden />
            <div>Last firing {relativeTime(t.lastFiredAt)} was {t.lastNote}.</div>
          </div>
        )}
      </div>
    </section>
  );
}

function settingsOf(t: Trigger): TriggerSettings {
  return {
    name: t.name, mode: t.mode, enabled: t.enabled, repositoryIds: t.repositoryIds, cron: t.cron,
    timezone: t.timezone, pollMinutes: t.pollMinutes, remediate: t.remediate, recipients: t.recipients,
  };
}

function TriggerForm({ trigger, repos, onSaved, onCancel }: {
  trigger: Trigger | null; repos: Repository[]; onSaved: () => void; onCancel: () => void;
}) {
  const initial = parseCron(trigger?.cron ?? null);
  const [name, setName] = useState(trigger?.name ?? "");
  const [mode, setMode] = useState<TriggerMode>(trigger?.mode ?? "SCHEDULED");
  const [frequency, setFrequency] = useState<Frequency>(initial.frequency);
  const [time, setTime] = useState(initial.time);
  const [weekday, setWeekday] = useState(initial.weekday);
  const [cron, setCron] = useState(initial.cron);
  const [timezone, setTimezone] = useState(trigger?.timezone ?? browserTimezone());
  const [poll, setPoll] = useState(String(trigger?.pollMinutes ?? 15));
  const [allRepos, setAllRepos] = useState(trigger ? trigger.repositoryIds === null : true);
  const [selected, setSelected] = useState<Set<number>>(new Set(trigger?.repositoryIds ?? []));
  const [remediate, setRemediate] = useState(trigger?.remediate ?? true);
  const [recipients, setRecipients] = useState((trigger?.recipients ?? []).join(", "));
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const zones = timezones();
  const candidates = repos.filter((r) => !r.removedAt);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    if (!allRepos && selected.size === 0) {
      setError("Pick at least one repository, or choose all enabled repositories.");
      return;
    }
    const settings: TriggerSettings = {
      name: name.trim(),
      mode,
      enabled: trigger?.enabled ?? true,
      repositoryIds: allRepos ? null : [...selected],
      cron: mode === "SCHEDULED" ? toCron({ frequency, time, weekday, cron }) : null,
      timezone,
      pollMinutes: mode === "CONTINUOUS" ? Number(poll) : null,
      remediate,
      recipients: recipients.split(/[\s,;]+/).map((r) => r.trim()).filter(Boolean),
    };
    setSaving(true);
    setError(null);
    try {
      if (trigger) await api.updateTrigger(trigger.id, settings);
      else await api.createTrigger(settings);
      onSaved();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
      setSaving(false);
    }
  };

  const toggleRepo = (id: number) => setSelected((s) => {
    const next = new Set(s);
    if (next.has(id)) next.delete(id);
    else next.add(id);
    return next;
  });

  return (
    <section className="card trigger-form" aria-labelledby="trigger-form-title" style={{ marginBottom: 16 }}>
      <div className="card-head">
        <h2 id="trigger-form-title">{trigger ? `Edit ${trigger.name}` : "New trigger"}</h2>
      </div>
      <form className="card-body form-grid" onSubmit={submit}>
        <label className="field">
          Name
          <input type="text" value={name} onChange={(e) => setName(e.target.value)} required maxLength={80}
            placeholder={mode === "SCHEDULED" ? "Weekday morning run" : "Watch for new advisories"} />
        </label>

        <div className="field">
          <span id="mode-label">Mode</span>
          <div className="segmented" role="group" aria-labelledby="mode-label">
            <button type="button" aria-pressed={mode === "SCHEDULED"} onClick={() => setMode("SCHEDULED")}>
              <CalendarBlank size={16} aria-hidden /> Scheduled
            </button>
            <button type="button" aria-pressed={mode === "CONTINUOUS"} onClick={() => setMode("CONTINUOUS")}>
              <Pulse size={16} aria-hidden /> Continuous
            </button>
          </div>
          <span className="field-help">
            {mode === "SCHEDULED"
              ? "A full run at fixed times, reported and emailed every time."
              : "Polls advisories and reacts to new commits. Emails only when it finds new work."}
          </span>
        </div>

        {mode === "SCHEDULED" ? (
          <fieldset className="choice field span-2">
            <legend>When</legend>
            <div className="row" style={{ gap: 12, alignItems: "flex-end" }}>
              <label className="field">
                <span className="field-help">Repeat</span>
                <select value={frequency} onChange={(e) => setFrequency(e.target.value as Frequency)}>
                  <option value="DAILY">Every day</option>
                  <option value="WEEKDAYS">Weekdays (Mon–Fri)</option>
                  <option value="WEEKLY">Once a week</option>
                  <option value="CUSTOM">Custom (cron)</option>
                </select>
              </label>
              {frequency === "WEEKLY" && (
                <label className="field">
                  <span className="field-help">On</span>
                  <select value={weekday} onChange={(e) => setWeekday(e.target.value)}>
                    {WEEKDAYS.map((d) => <option key={d.value} value={d.value}>{d.label}</option>)}
                  </select>
                </label>
              )}
              {frequency !== "CUSTOM" ? (
                <label className="field">
                  <span className="field-help">At</span>
                  <input type="time" value={time} onChange={(e) => setTime(e.target.value)} required />
                </label>
              ) : (
                <label className="field" style={{ flex: "1 1 220px" }}>
                  <span className="field-help">Cron: seconds, minutes, hours, day, month, weekday</span>
                  <input type="text" className="mono" value={cron} onChange={(e) => setCron(e.target.value)} required
                    placeholder="0 30 5 * * MON-FRI" />
                </label>
              )}
              <label className="field" style={{ flex: "1 1 200px" }}>
                <span className="field-help">Timezone</span>
                <select value={timezone} onChange={(e) => setTimezone(e.target.value)}>
                  {zones.map((z) => <option key={z} value={z}>{z.replace(/_/g, " ")}</option>)}
                </select>
              </label>
            </div>
          </fieldset>
        ) : (
          <label className="field">
            Poll advisories every
            <span className="row" style={{ gap: 8 }}>
              <input type="number" min={5} max={10080} step={1} value={poll} onChange={(e) => setPoll(e.target.value)}
                required style={{ width: 110 }} aria-describedby="poll-help" />
              <span className="muted" style={{ fontWeight: 400 }}>minutes</span>
            </span>
            <span className="field-help" id="poll-help">
              At least 5. A new commit on a repository's default branch is checked within a minute anyway.
            </span>
          </label>
        )}

        <fieldset className="choice field span-2">
          <legend>Repositories</legend>
          <label className="radio">
            <input type="radio" name="group" checked={allRepos} onChange={() => setAllRepos(true)} />
            <span>All enabled repositories, including ones added later</span>
          </label>
          <label className="radio">
            <input type="radio" name="group" checked={!allRepos} onChange={() => setAllRepos(false)} />
            <span>Only these</span>
          </label>
          {!allRepos && (
            <div className="repo-picks">
              {candidates.length === 0 && <span className="subtle">No repositories yet.</span>}
              {candidates.map((r) => (
                <label key={r.id} className="radio">
                  <input type="checkbox" checked={selected.has(r.id)} onChange={() => toggleRepo(r.id)} />
                  <span className="wrap-anywhere">{r.fullName}{!r.enabled && <span className="subtle"> (disabled)</span>}</span>
                </label>
              ))}
            </div>
          )}
        </fieldset>

        <label className="radio check span-2">
          <input type="checkbox" checked={remediate} onChange={(e) => setRemediate(e.target.checked)} />
          <span>
            Prepare upgrade PRs
            <span className="field-help">
              Patch, verify and build each repository{mode === "CONTINUOUS" ? " that has new findings" : ""}, then open
              ready or draft pull requests. Off: detection and email only.
            </span>
          </span>
        </label>

        <label className="field span-2">
          Email
          <input type="text" value={recipients} onChange={(e) => setRecipients(e.target.value)}
            placeholder="security@example.com, oncall@example.com" aria-describedby="recipients-help" />
          <span className="field-help" id="recipients-help">
            Comma-separated. Leave empty to email the operators configured on the server.
          </span>
        </label>

        {error && <div className="span-2"><ErrorAlert message={error} /></div>}
        <div className="row span-2">
          <button type="submit" className="btn btn-primary" disabled={saving}>
            {saving ? "Saving…" : trigger ? "Save changes" : "Create trigger"}
          </button>
          <button type="button" className="btn btn-ghost" onClick={onCancel} disabled={saving}>Cancel</button>
        </div>
      </form>
    </section>
  );
}
