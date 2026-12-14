import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// The dashboard talks to the backend through this proxy, so the session and XSRF cookies are same-origin.
// PATCHPROOF_API points it at another backend (e.g. a second instance on another port).
const env = (globalThis as { process?: { env: Record<string, string | undefined> } }).process?.env ?? {};
const backend = env.PATCHPROOF_API ?? "http://localhost:8085";

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    // /oauth2 and /login/oauth2 carry "Sign in with GitHub". The OAuth callback lands on the backend's own URL
    // (e.g. localhost:8085); the session cookie is shared by localhost ports, and it then redirects to publicUrl.
    proxy: {
      "/api": backend,
      "/oauth2": backend,
      "/login/oauth2": backend,
    },
  },
});
