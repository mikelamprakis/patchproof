import { Component, StrictMode, useEffect, useState, type ReactNode } from "react";
import { createRoot } from "react-dom/client";
import { BrowserRouter, Route, Routes, useLocation } from "react-router-dom";
import "./styles.css";
import { api } from "./api";
import { Layout } from "./components/Layout";
import { LoginPage } from "./pages/LoginPage";
import { RepositoriesPage } from "./pages/RepositoriesPage";
import { FindingsPage } from "./pages/FindingsPage";
import { FindingDetailPage } from "./pages/FindingDetailPage";
import { ScansPage } from "./pages/ScansPage";
import { ScanDetailPage } from "./pages/ScanDetailPage";
import { ReportPage } from "./pages/ReportPage";
import { GitHubPage } from "./pages/GitHubPage";
import { SetupPage } from "./pages/SetupPage";
import { AutomationPage } from "./pages/AutomationPage";
import { IntegrationPage } from "./pages/IntegrationPage";
import { AiRepairPage } from "./pages/AiRepairPage";

function App() {
  const [user, setUser] = useState<string | null | undefined>(undefined);
  const { pathname } = useLocation();

  useEffect(() => {
    api.me().then((me) => setUser(me.username)).catch(() => setUser(null));
  }, []);

  if (user === undefined) return null;
  // The setup runs before anyone can sign in, so it is reachable signed out.
  if (pathname === "/setup") return <SetupPage signedIn={user !== null} />;
  if (user === null) return <LoginPage onSignedIn={setUser} />;

  const signOut = async () => {
    await api.logout().catch(() => undefined);
    setUser(null);
  };

  return (
    <Routes>
      <Route element={<Layout username={user} onSignOut={signOut} />}>
        <Route index element={<RepositoriesPage />} />
        <Route path="findings" element={<FindingsPage />} />
        <Route path="findings/:id" element={<FindingDetailPage />} />
        <Route path="scans" element={<ScansPage />} />
        <Route path="scans/:id" element={<ScanDetailPage />} />
        <Route path="scans/:id/reports/:kind" element={<ReportPage />} />
        <Route path="automation" element={<AutomationPage />} />
        <Route path="integration" element={<IntegrationPage />} />
        <Route path="github" element={<GitHubPage />} />
        <Route path="ai-repair" element={<AiRepairPage />} />
        <Route path="*" element={<p>Page not found.</p>} />
      </Route>
    </Routes>
  );
}

/** Shows a message instead of a blank page when a view throws while rendering. */
class ErrorBoundary extends Component<{ children: ReactNode }, { error: Error | null }> {
  state = { error: null as Error | null };
  static getDerivedStateFromError(error: Error) {
    return { error };
  }
  render() {
    if (!this.state.error) return this.props.children;
    return (
      <div className="alert error" role="alert" style={{ margin: 24 }}>
        <div>
          This page could not be displayed ({this.state.error.message}).{" "}
          <button className="link-btn" onClick={() => location.reload()}>Reload</button>
        </div>
      </div>
    );
  }
}

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <BrowserRouter>
      <ErrorBoundary>
        <App />
      </ErrorBoundary>
    </BrowserRouter>
  </StrictMode>,
);
