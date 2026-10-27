// Application shell: login gate, top navigation (Repositories / Chat / Agent / Evaluation) and repo selection.
import { useCallback, useEffect, useState } from "react";
import { AgentView } from "./components/AgentView";
import { Chat } from "./components/Chat";
import { EvalDashboard } from "./components/EvalDashboard";
import { Login } from "./components/Login";
import { RepoManager } from "./components/RepoManager";
import { Button, ErrorBox } from "./components/ui";
import { api, clearSession, loadSession, onUnauthorized } from "./lib/api";
import type { Repo, Session } from "./lib/types";

type Tab = "repos" | "chat" | "agent" | "eval";

const TABS: { id: Tab; label: string }[] = [
  { id: "repos", label: "Repositories" },
  { id: "chat", label: "Chat" },
  { id: "agent", label: "Agent" },
  { id: "eval", label: "Evaluation" },
];

// Root component.
export default function App() {
  const [session, setSession] = useState<Session | null>(() => loadSession());
  const [tab, setTab] = useState<Tab>("repos");
  const [repos, setRepos] = useState<Repo[]>([]);
  const [repoId, setRepoId] = useState<number | null>(null);
  const [error, setError] = useState<string | null>(null);

  // Return to the login screen when the token expires.
  useEffect(() => onUnauthorized(() => setSession(null)), []);

  // Loads the repositories visible to the user.
  const reload = useCallback(async () => {
    try {
      const list = await api<Repo[]>("/api/repos");
      setRepos(list);
      setError(null);
      setRepoId((current) => current ?? list.find((r) => r.chunkCount > 0)?.id ?? null);
    } catch (e) {
      setError((e as Error).message);
    }
  }, []);

  // Initial load after login.
  useEffect(() => {
    if (session) {
      void reload();
    }
  }, [session, reload]);

  if (!session) {
    return <Login onLogin={setSession} />;
  }
  const repo = repos.find((r) => r.id === repoId) ?? null;
  const queryable = repos.filter((r) => r.chunkCount > 0);

  return (
    <div className="flex min-h-full flex-col">
      <header className="sticky top-0 z-10 border-b border-slate-200 bg-white/90 backdrop-blur dark:border-slate-800 dark:bg-slate-900/90">
        <div className="mx-auto flex max-w-7xl flex-wrap items-center gap-3 px-4 py-2">
          <div className="flex items-center gap-2">
            <span className="flex h-8 w-8 items-center justify-center rounded-lg bg-brand-600 font-mono text-xs font-bold text-white">{"</>"}</span>
            <span className="font-semibold">CodeMentor AI</span>
          </div>
          <nav className="flex gap-1 overflow-x-auto">
            {TABS.map((t) => (
              <button
                key={t.id}
                onClick={() => setTab(t.id)}
                className={`rounded-lg px-3 py-1.5 text-sm ${tab === t.id ? "bg-brand-50 font-medium text-brand-700 dark:bg-blue-950 dark:text-blue-300" : "text-slate-600 hover:bg-slate-100 dark:text-slate-300 dark:hover:bg-slate-800"}`}
              >
                {t.label}
              </button>
            ))}
          </nav>
          <div className="ml-auto flex items-center gap-2">
            {(tab === "chat" || tab === "agent") && queryable.length > 0 && (
              <select
                aria-label="Repository"
                value={repoId ?? ""}
                onChange={(e) => setRepoId(Number(e.target.value))}
                className="max-w-52 rounded-lg border border-slate-300 bg-white px-2 py-1.5 text-sm dark:border-slate-700 dark:bg-slate-950"
              >
                {queryable.map((r) => (
                  <option key={r.id} value={r.id}>
                    {r.name}
                  </option>
                ))}
              </select>
            )}
            <span className="hidden text-xs text-slate-500 sm:inline">{session.email}</span>
            <Button
              variant="ghost"
              onClick={() => {
                clearSession();
                setSession(null);
              }}
            >
              Sign out
            </Button>
          </div>
        </div>
      </header>
      <main className="mx-auto w-full max-w-7xl flex-1 px-4 py-4">
        <ErrorBox message={error} />
        {tab === "repos" && (
          <RepoManager
            session={session}
            repos={repos}
            reload={reload}
            onOpen={(r) => {
              setRepoId(r.id);
              setTab("chat");
            }}
          />
        )}
        {(tab === "chat" || tab === "agent") &&
          (repo && repo.chunkCount > 0 ? (
            tab === "chat" ? <Chat repo={repo} /> : <AgentView repo={repo} />
          ) : (
            <p className="text-sm text-slate-500">Index a repository first (Repositories tab), then select it here.</p>
          ))}
        {tab === "eval" && <EvalDashboard />}
      </main>
    </div>
  );
}
