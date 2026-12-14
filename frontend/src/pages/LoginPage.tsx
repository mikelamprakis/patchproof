import { useEffect, useState } from "react";
import { GithubLogo, ShieldCheck } from "@phosphor-icons/react";
import { api } from "../api";
import { ErrorAlert } from "../components/ui";

export function LoginPage({ onSignedIn }: { onSignedIn: (username: string) => void }) {
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(() => signInMessage());
  const [providers, setProviders] = useState({ password: true, github: false, setup: false });

  useEffect(() => {
    api.providers().then(setProviders).catch(() => undefined);
    if (new URLSearchParams(location.search).has("signin")) history.replaceState(null, "", location.pathname);
  }, []);

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      await api.login(username, password);
      const me = await api.me();
      onSignedIn(me.username);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Sign-in failed.");
      setBusy(false);
    }
  };

  return (
    <div className="login">
      <div className="card">
        <div className="row" style={{ gap: 10 }}>
          <span className="brand-mark" aria-hidden>
            <ShieldCheck size={18} weight="bold" color="#fff" />
          </span>
          <h1>PatchProof</h1>
        </div>
        <p className="muted" style={{ marginTop: 8 }}>
          Sign in to review dependency findings and scan runs.
        </p>
        {error && <ErrorAlert message={error} />}
        {providers.setup && (
          <div className="alert info">
            <GithubLogo size={20} weight="fill" aria-hidden />
            <div>
              PatchProof isn't connected to GitHub yet. <a href="/setup">Connect it in one click</a>
            </div>
          </div>
        )}
        {providers.github && (
          <>
            {/* A full-page navigation: the OAuth dance runs through GitHub and comes back signed in. */}
            <a className="btn btn-github" href="/oauth2/authorization/github">
              <GithubLogo size={20} weight="fill" aria-hidden /> Sign in with GitHub
            </a>
            {providers.password && <div className="divider"><span>or with a password</span></div>}
          </>
        )}
        {providers.password && (
        <form onSubmit={submit} noValidate>
          <label className="field">
            Username
            <input type="text" name="username" autoComplete="username" required value={username}
              onChange={(e) => setUsername(e.target.value)} />
          </label>
          <label className="field">
            Password
            <input type="password" name="password" autoComplete="current-password" required value={password}
              onChange={(e) => setPassword(e.target.value)} />
          </label>
          <button className="btn btn-primary" type="submit" disabled={busy || !username || !password}>
            {busy ? "Signing in…" : "Sign in"}
          </button>
        </form>
        )}
      </div>
    </div>
  );
}

/** The reason a GitHub sign-in came back unsuccessful (?signin=denied|failed). */
function signInMessage(): string | null {
  const reason = new URLSearchParams(location.search).get("signin");
  if (reason === "denied") return "That GitHub account is not a PatchProof operator. Ask an administrator to add your login.";
  if (reason === "failed") return "GitHub sign-in did not complete. Try again.";
  return null;
}
