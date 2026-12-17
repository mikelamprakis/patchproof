import { useCallback, useEffect, useRef, useState } from "react";
import { CheckCircle, CircleNotch, Warning, WarningOctagon, XCircle, Clock, MinusCircle } from "@phosphor-icons/react";
import type { DependencyPath } from "../api";

/** Loads data, optionally re-polling while `pollWhile` holds. Keeps old data visible during refreshes. */
export function useLoad<T>(load: () => Promise<T>, deps: unknown[], pollWhile?: (data: T) => boolean) {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<string | null>(null);
  const loadRef = useRef(load);
  loadRef.current = load;

  const refresh = useCallback(async () => {
    try {
      const value = await loadRef.current();
      setData(value);
      setError(null);
      return value;
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
      return null;
    }
  }, []);

  useEffect(() => {
    let cancelled = false;
    let timer: number | undefined;
    const tick = async () => {
      const value = await refresh();
      if (!cancelled && value && pollWhile?.(value)) timer = window.setTimeout(tick, 1500);
    };
    setData(null);
    tick();
    return () => {
      cancelled = true;
      window.clearTimeout(timer);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, deps);

  return { data, error, refresh, setData };
}

export function formatTime(iso: string | null | undefined): string {
  if (!iso) return "—";
  return new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "short" }).format(new Date(iso));
}

export function relativeTime(iso: string | null | undefined): string {
  if (!iso) return "never";
  const seconds = Math.round((Date.now() - new Date(iso).getTime()) / 1000);
  const rtf = new Intl.RelativeTimeFormat(undefined, { numeric: "auto" });
  if (Math.abs(seconds) < 60) return rtf.format(-seconds, "second");
  if (Math.abs(seconds) < 3600) return rtf.format(-Math.round(seconds / 60), "minute");
  if (Math.abs(seconds) < 86400) return rtf.format(-Math.round(seconds / 3600), "hour");
  return rtf.format(-Math.round(seconds / 86400), "day");
}

export function shortSha(sha: string | null | undefined) {
  return sha ? sha.slice(0, 12) : "—";
}

export function duration(from: string | null, to: string | null): string {
  if (!from || !to) return "—";
  const ms = new Date(to).getTime() - new Date(from).getTime();
  return ms < 1000 ? `${ms} ms` : `${(ms / 1000).toFixed(1)} s`;
}

export function SeverityBadge({ severity }: { severity: string | null }) {
  const label = severity ? severity.charAt(0) + severity.slice(1).toLowerCase() : "Unrated";
  return <span className={`badge sev-${(severity ?? "none").toLowerCase()}`}>{label}</span>;
}

const ORIGIN_LABEL: Record<string, { label: string; title: string; cls: string }> = {
  ONBOARDING: { label: "Onboarding", title: "Found on the repository's first scan", cls: "outline" },
  NEW_ADVISORY: { label: "New advisory", title: "A new advisory matched a dependency that did not change", cls: "info" },
  INTRODUCED_BY_CHANGE: { label: "Introduced by change", title: "Arrived with a dependency change", cls: "warn" },
};

export function OriginBadge({ origin }: { origin: string }) {
  const o = ORIGIN_LABEL[origin] ?? { label: origin, title: origin, cls: "" };
  return (
    <span className={`badge ${o.cls}`} title={o.title}>
      {o.label}
    </span>
  );
}

const STATUS: Record<string, { cls: string; icon: React.ReactNode; label: string }> = {
  COMPLETED: { cls: "ok", icon: <CheckCircle weight="fill" aria-hidden />, label: "Completed" },
  INCOMPLETE: { cls: "warn", icon: <Warning weight="fill" aria-hidden />, label: "Incomplete" },
  FAILED: { cls: "fail", icon: <XCircle weight="fill" aria-hidden />, label: "Failed" },
  RUNNING: { cls: "info", icon: <CircleNotch className="spin" aria-hidden />, label: "Running" },
  QUEUED: { cls: "", icon: <Clock aria-hidden />, label: "Queued" },
  PENDING: { cls: "", icon: <Clock aria-hidden />, label: "Pending" },
  SKIPPED: { cls: "outline", icon: <MinusCircle aria-hidden />, label: "Skipped" },
  OPEN: { cls: "fail", icon: <WarningOctagon weight="fill" aria-hidden />, label: "Open" },
  RESOLVED: { cls: "ok", icon: <CheckCircle weight="fill" aria-hidden />, label: "Resolved" },
};

export function StatusBadge({ status }: { status: string | null }) {
  if (!status) return <span className="badge outline">Not scanned</span>;
  const s = STATUS[status] ?? { cls: "", icon: null, label: status };
  return (
    <span className={`badge ${s.cls}`}>
      {s.icon}
      {s.label}
    </span>
  );
}

/** module → … → vulnerable package, with the module and target highlighted. */
export const ECOSYSTEM: Record<string, string> = { Maven: "Maven", npm: "npm", PyPI: "Python" };

/** A project inside a repository, as people write it: "frontend/". */
export const projectFolder = (dir: string) => (dir ? `${dir}/` : "root folder");

export function PathView({ path }: { path: DependencyPath }) {
  return (
    <div className="path" aria-label={`Dependency path: ${path.path.join(" then ")}`}>
      {path.path.map((node, i) => (
        <span key={i} className="row" style={{ gap: 4 }}>
          {i > 0 && (
            <span className="path-sep" aria-hidden>
              →
            </span>
          )}
          <span className={`path-node ${i === 0 ? "module" : i === path.path.length - 1 ? "target" : ""}`}>{node}</span>
        </span>
      ))}
      {path.scope !== "compile" && path.scope !== "prod" && <span className="badge outline">{path.scope}</span>}
    </div>
  );
}

export function ErrorAlert({ message, onRetry }: { message: string; onRetry?: () => void }) {
  return (
    <div className="alert error" role="alert">
      <XCircle size={18} weight="fill" aria-hidden />
      <div>
        {message}
        {onRetry && (
          <>
            {" "}
            <button className="link-btn" onClick={onRetry}>
              Try again
            </button>
          </>
        )}
      </div>
    </div>
  );
}

export function SkeletonRows({ rows = 4 }: { rows?: number }) {
  return (
    <div className="card-body stack" aria-busy="true" aria-label="Loading">
      {Array.from({ length: rows }, (_, i) => (
        <div key={i} className="skeleton" style={{ width: `${90 - i * 12}%` }} />
      ))}
    </div>
  );
}
