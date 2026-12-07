import { useState } from "react";
import { ShieldCheck } from "@phosphor-icons/react";
import { api } from "../api";
import { ErrorAlert } from "../components/ui";

export function LoginPage({ onSignedIn }: { onSignedIn: (username: string) => void }) {
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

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
        <form onSubmit={submit} noValidate>
          {error && <ErrorAlert message={error} />}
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
      </div>
    </div>
  );
}
