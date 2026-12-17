import { useEffect, useRef, useState } from "react";
import { ArrowRight, ArrowSquareOut, CheckCircle, DownloadSimple, GithubLogo, ShieldCheck } from "@phosphor-icons/react";
import { api, type SetupStatus } from "../api";
import { ErrorAlert } from "../components/ui";

const PERMISSION_LABELS: Record<string, string> = {
  contents: "Contents: push the upgrade branch",
  pull_requests: "Pull requests: open and update the upgrade PR",
  statuses: "Commit statuses: report the verification result",
  metadata: "Metadata: list the repositories you select",
};

/**
 * One-click GitHub App setup. PatchProof hands the browser a manifest; the browser posts it to GitHub, where the
 * person confirms "Create GitHub App"; GitHub sends them back here with the app created and its keys stored.
 */
export function SetupPage({ signedIn }: { signedIn: boolean }) {
  const params = new URLSearchParams(location.search);
  const justCreated = params.has("done");
  const [status, setStatus] = useState<SetupStatus | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(params.get("error"));

  useEffect(() => {
    api.setupStatus().then(setStatus).catch((e) => setLoadError(e instanceof Error ? e.message : String(e)));
    if (params.has("error")) history.replaceState(null, "", "/setup" + (justCreated ? "?done=1" : ""));
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const step = !status?.configured ? 1 : signedIn ? 3 : 2;   // create → sign in → install

  return (
    <div className="login setup">
      <main className="card" aria-labelledby="setup-title">
        <div className="row" style={{ gap: 10 }}>
          <span className="brand-mark" aria-hidden>
            <ShieldCheck size={18} weight="bold" color="#fff" />
          </span>
          <h1 id="setup-title">Connect PatchProof to GitHub</h1>
        </div>
        <ol className="steps" aria-label="Setup progress">
          {["Create the app", "Sign in", "Install it"].map((label, i) => (
            <li key={label} className={i + 1 < step ? "done" : i + 1 === step ? "current" : ""}
              aria-current={i + 1 === step ? "step" : undefined}>
              <span className="step-dot" aria-hidden>{i + 1 < step ? <CheckCircle weight="fill" size={20} /> : i + 1}</span>
              {label}
            </li>
          ))}
        </ol>

        {loadError && <ErrorAlert message={loadError} />}
        {error && <ErrorAlert message={error} />}
        {!status && !loadError && <p className="muted" style={{ marginTop: 16 }}>Loading…</p>}
        {status && !status.configured && <CreateForm status={status} onError={setError} />}
        {status?.configured && <Connected status={status} signedIn={signedIn} justCreated={justCreated} />}
      </main>
    </div>
  );
}

function CreateForm({ status, onError }: { status: SetupStatus; onError: (m: string | null) => void }) {
  const [code, setCode] = useState("");
  const [name, setName] = useState(status.suggestedName);
  const [owner, setOwner] = useState<"user" | "org">("user");
  const [org, setOrg] = useState("");
  const [webhooks, setWebhooks] = useState(status.webhooksSuggested);
  const [busy, setBusy] = useState(false);
  const codeRef = useRef<HTMLInputElement>(null);

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    setBusy(true);
    onError(null);
    try {
      const res = await api.setupManifest({
        setupCode: status.codeRequired ? code.trim() : undefined,
        name: name.trim(),
        organization: owner === "org" ? org.trim() : undefined,
        webhooks,
      });
      // GitHub's manifest flow is a form POST from the browser to github.com, not an API call.
      const form = document.createElement("form");
      form.method = "post";
      form.action = res.action;
      const input = document.createElement("input");
      input.type = "hidden";
      input.name = "manifest";
      input.value = JSON.stringify(res.manifest);
      form.appendChild(input);
      document.body.appendChild(form);
      form.submit();
    } catch (err) {
      onError(err instanceof Error ? err.message : String(err));
      setBusy(false);
      if (status.codeRequired) codeRef.current?.focus();
    }
  };

  const ready = (!status.codeRequired || code.trim()) && name.trim() && (owner === "user" || org.trim());

  return (
    <form onSubmit={submit} noValidate>
      <p className="muted">
        PatchProof creates its own private GitHub App for you. You confirm on GitHub, and the app's keys come straight
        back here: nothing to copy or download.
      </p>
      {status.codeRequired && (
        <label className="field">
          Setup code
          <input ref={codeRef} type="text" className="mono" name="setup-code" autoComplete="off" spellCheck={false} required
            value={code} onChange={(e) => setCode(e.target.value)} aria-describedby="code-help" />
          <span id="code-help" className="field-help">
            Printed in the PatchProof log when it starts, to prove you run this server. It changes on every restart.
          </span>
        </label>
      )}
      <label className="field">
        App name
        <input type="text" name="app-name" required maxLength={34} value={name} onChange={(e) => setName(e.target.value)}
          aria-describedby="name-help" />
        <span id="name-help" className="field-help">Shown on pull requests as the author. Must be unique on GitHub.</span>
      </label>
      <fieldset className="field choice">
        <legend>Who owns the app</legend>
        <label className="radio">
          <input type="radio" name="owner" checked={owner === "user"} onChange={() => setOwner("user")} />
          <span>My personal GitHub account</span>
        </label>
        <label className="radio">
          <input type="radio" name="owner" checked={owner === "org"} onChange={() => setOwner("org")} />
          <span>An organization I administer</span>
        </label>
        {owner === "org" && (
          <label className="field nested">
            Organization name
            <input type="text" name="organization" autoComplete="off" spellCheck={false} placeholder="acme" required value={org}
              onChange={(e) => setOrg(e.target.value)} />
          </label>
        )}
      </fieldset>
      <label className="radio check">
        <input type="checkbox" checked={webhooks} onChange={(e) => setWebhooks(e.target.checked)} aria-describedby="hook-help" />
        <span>
          Instant updates through webhooks
          <span id="hook-help" className="field-help">
            {status.webhooksSuggested
              ? `GitHub notifies ${status.publicUrl} the moment code is pushed.`
              : `GitHub can't reach ${status.publicUrl}, so leave this off: PatchProof checks GitHub every few minutes instead.`}
          </span>
        </span>
      </label>
      <details className="perms">
        <summary>What the app may do</summary>
        <ul>
          {Object.keys(status.permissions).map((p) => (
            <li key={p}>{PERMISSION_LABELS[p] ?? `${p}: ${status.permissions[p]}`}</li>
          ))}
        </ul>
        <p className="field-help">Only on the repositories you choose when you install it. The app is private to its owner.</p>
      </details>
      <button className="btn btn-github" type="submit" disabled={busy || !ready}>
        <GithubLogo size={20} weight="fill" aria-hidden /> {busy ? "Opening GitHub…" : "Create the app on GitHub"}
      </button>
    </form>
  );
}

function Connected({ status, signedIn, justCreated }: { status: SetupStatus; signedIn: boolean; justCreated: boolean }) {
  const fromConfig = status.source === "config";
  return (
    <div className="stack" style={{ marginTop: 20 }}>
      <div className="alert success" role="status">
        <CheckCircle weight="fill" size={20} aria-hidden />
        <div>
          {justCreated ? "GitHub created " : "PatchProof uses "}
          <strong>{status.appName ?? status.slug}</strong>
          {fromConfig ? " from its configuration file." : status.owner ? ` (owned by ${status.owner}).` : "."}
          {justCreated && " Its keys are stored on this server."}
        </div>
      </div>
      {!signedIn && (
        <section aria-labelledby="signin-h">
          <h2 id="signin-h" className="step-title">Sign in</h2>
          {status.signInConfigured ? (
            <>
              <p className="muted">
                {justCreated
                  ? "The first GitHub account to sign in from this browser becomes PatchProof's operator."
                  : "Operators sign in with their GitHub account."}
              </p>
              <a className="btn btn-github" style={{ marginTop: 8 }} href="/oauth2/authorization/github">
                <GithubLogo size={20} weight="fill" aria-hidden /> Sign in with GitHub
              </a>
            </>
          ) : (
            <a className="btn btn-primary full" href="/">Go to sign-in</a>
          )}
        </section>
      )}
      <section aria-labelledby="install-h">
        <h2 id="install-h" className="step-title">Install it on your repositories</h2>
        <p className="muted">
          {signedIn
            ? "Pick the repositories PatchProof may scan and patch. GitHub brings you back here and PatchProof syncs them; you can change the selection any time."
            : "After signing in, pick the repositories PatchProof may scan and patch."}
        </p>
        {signedIn && status.installUrl && (
          <>
            <a className="btn btn-primary full" href={status.installUrl}>
              Choose repositories on GitHub <ArrowSquareOut size={18} aria-hidden />
            </a>
            <a className="btn btn-ghost full" href="/github">
              Skip for now <ArrowRight size={18} aria-hidden />
            </a>
          </>
        )}
      </section>
      {signedIn && <LogoStep status={status} />}
    </div>
  );
}

/** Where the app's own settings are on GitHub; its list of apps when we do not know who owns it. */
function appSettingsUrl(status: SetupStatus): string | null {
  const web = status.installUrl?.split("/apps/")[0];
  if (!web) return null;
  if (!status.owner) return `${web}/settings/apps`;
  return status.ownerType === "Organization"
    ? `${web}/organizations/${status.owner}/settings/apps/${status.slug}`
    : `${web}/settings/apps/${status.slug}`;
}

/** GitHub has no API for an app's logo, so its owner uploads it. */
function LogoStep({ status }: { status: SetupStatus }) {
  const settings = appSettingsUrl(status);
  return (
    <section aria-labelledby="logo-h">
      <h2 id="logo-h" className="step-title">Add the logo <span className="field-help">(optional)</span></h2>
      <div className="logo-step">
        <img src="/patchproof-logo.png" alt="PatchProof logo" width={48} height={48} />
        <p className="muted">
          GitHub shows a generated picture until you upload one. Download the logo, then upload it under{" "}
          <strong>Display information</strong> in the app's settings.
        </p>
      </div>
      <a className="btn full" href="/patchproof-logo.png" download="patchproof-logo.png">
        <DownloadSimple size={18} aria-hidden /> Download the logo
      </a>
      {settings && (
        <a className="btn full" href={settings} target="_blank" rel="noopener">
          Open the app's settings <ArrowSquareOut size={18} aria-hidden />
          <span className="sr-only">(opens in a new tab)</span>
        </a>
      )}
    </section>
  );
}
