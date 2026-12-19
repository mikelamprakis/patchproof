import { NavLink, Outlet, useLocation } from "react-router-dom";
import { useEffect, useRef } from "react";
import { Bug, ClockCounterClockwise, GitBranch, GithubLogo, Lightning, PlugsConnected, SignOut, ShieldCheck, Sparkle } from "@phosphor-icons/react";

export function Layout({ username, onSignOut }: { username: string; onSignOut: () => void }) {
  const mainRef = useRef<HTMLElement>(null);
  const location = useLocation();

  // Move focus to the content on navigation so screen readers announce the new page.
  useEffect(() => {
    mainRef.current?.focus({ preventScroll: true });
  }, [location.pathname]);

  return (
    <div className="shell">
      <a className="skip-link" href="#main">
        Skip to content
      </a>
      <header className="sidebar">
        <NavLink to="/" className="brand" aria-label="PatchProof home">
          <span className="brand-mark" aria-hidden>
            <ShieldCheck size={18} weight="bold" color="#fff" />
          </span>
          <span>PatchProof</span>
        </NavLink>
        <nav className="nav" aria-label="Main">
          <NavLink to="/" end>
            <GitBranch size={20} aria-hidden />
            <span>Repositories</span>
          </NavLink>
          <NavLink to="/findings">
            <Bug size={20} aria-hidden />
            <span>Findings</span>
          </NavLink>
          <NavLink to="/scans">
            <ClockCounterClockwise size={20} aria-hidden />
            <span>Scan runs</span>
          </NavLink>
          <NavLink to="/automation">
            <Lightning size={20} aria-hidden />
            <span>Automation</span>
          </NavLink>
          <NavLink to="/integration">
            <PlugsConnected size={20} aria-hidden />
            <span>Integration tests</span>
          </NavLink>
          <NavLink to="/ai-repair">
            <Sparkle size={20} aria-hidden />
            <span>AI repair</span>
          </NavLink>
          <NavLink to="/github">
            <GithubLogo size={20} aria-hidden />
            <span>GitHub</span>
          </NavLink>
        </nav>
        <div className="sidebar-foot">
          <span className="who">Signed in as {username}</span>
          <button className="btn btn-ghost btn-sm" onClick={onSignOut} aria-label="Sign out">
            <SignOut size={18} aria-hidden />
            <span className="hide-sm">Sign out</span>
          </button>
        </div>
      </header>
      <main id="main" className="main" ref={mainRef} tabIndex={-1} style={{ outline: "none" }}>
        <Outlet />
      </main>
    </div>
  );
}
