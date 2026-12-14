import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// The dashboard talks to the backend through this proxy, so the session and XSRF cookies are same-origin.
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    // /oauth2 and /login/oauth2 carry "Sign in with GitHub". The OAuth callback lands on the backend's own URL
    // (localhost:8085); the session cookie is shared by localhost ports, and it then redirects to publicUrl.
    proxy: {
      "/api": "http://localhost:8085",
      "/oauth2": "http://localhost:8085",
      "/login/oauth2": "http://localhost:8085",
    },
  },
});
