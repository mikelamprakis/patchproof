import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// The dashboard talks to the backend through this proxy, so the session and XSRF cookies are same-origin.
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: { "/api": "http://localhost:8085" },
  },
});
