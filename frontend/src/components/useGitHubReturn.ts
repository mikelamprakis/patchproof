import { useCallback, useEffect, useRef, useState } from "react";
import { api } from "../api";

const pause = (ms: number) => new Promise((resolve) => window.setTimeout(resolve, ms));
const lastSync = async () =>
  (await api.githubStatus()).installations.map((i) => `${i.id}:${i.syncedAt}`).join();

export type GitHubReturn = "idle" | "checking" | "done" | "slow" | "failed";

/**
 * GitHub's repository settings open in a new tab. Call opened() when that link is clicked: each time the operator
 * comes back, PatchProof syncs with GitHub right away instead of waiting for the next periodic sync.
 */
export function useGitHubReturn(onSynced: () => unknown) {
  const [state, setState] = useState<GitHubReturn>("idle");
  const waiting = useRef(false);
  const busy = useRef(false);
  const done = useRef(onSynced);
  done.current = onSynced;

  useEffect(() => {
    let gone = false;
    const back = async () => {
      if (!waiting.current || busy.current || document.hidden) return;
      busy.current = true;
      setState("checking");
      try {
        const before = await lastSync();
        await api.githubSync();
        let synced = false;
        for (let i = 0; i < 20 && !synced && !gone; i++) {
          await pause(1500);
          synced = (await lastSync()) !== before;
        }
        if (gone) return;
        await done.current();
        setState(synced ? "done" : "slow");
      } catch {
        if (!gone) setState("failed");
      } finally {
        busy.current = false;
      }
    };
    window.addEventListener("focus", back);
    document.addEventListener("visibilitychange", back);
    return () => {
      gone = true;
      window.removeEventListener("focus", back);
      document.removeEventListener("visibilitychange", back);
    };
  }, []);

  const opened = useCallback(() => { waiting.current = true; }, []);
  return { state, opened };
}
