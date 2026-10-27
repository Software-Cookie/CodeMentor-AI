// Citations side panel: loads the cited lines (with a few lines of context) from the backend and highlights them.
import { useEffect, useState } from "react";
import { api } from "../lib/api";
import type { CitationTarget } from "../lib/citations";
import type { Snippet } from "../lib/types";
import { Button, ErrorBox, Spinner } from "./ui";

const CONTEXT_LINES = 6;

// Shows the snippet for a citation target in a repository.
export function CodePanel({ repoId, target, onClose }: { repoId: number; target: CitationTarget; onClose: () => void }) {
  const [snippet, setSnippet] = useState<Snippet | null>(null);
  const [error, setError] = useState<string | null>(null);

  // Fetch the lines whenever the target changes.
  useEffect(() => {
    let cancelled = false;
    setSnippet(null);
    setError(null);
    const start = Math.max(1, target.start - CONTEXT_LINES);
    const end = target.end + CONTEXT_LINES;
    api<Snippet>(`/api/repos/${repoId}/file?path=${encodeURIComponent(target.path)}&start=${start}&end=${end}`)
      .then((s) => !cancelled && setSnippet(s))
      .catch((e: Error) => !cancelled && setError(e.message));
    return () => {
      cancelled = true;
    };
  }, [repoId, target]);

  return (
    <aside className="flex h-full flex-col overflow-hidden rounded-xl border border-slate-200 bg-white dark:border-slate-800 dark:bg-slate-900">
      <header className="flex items-center justify-between gap-2 border-b border-slate-200 px-3 py-2 dark:border-slate-800">
        <div className="min-w-0">
          <p className="truncate font-mono text-xs text-slate-500">{target.path}</p>
          <p className="text-xs font-medium">
            Lines {target.start}-{target.end}
          </p>
        </div>
        <Button variant="ghost" onClick={onClose} aria-label="Close code panel">
          Close
        </Button>
      </header>
      <div className="min-h-0 flex-1 overflow-auto">
        {error && (
          <div className="p-3">
            <ErrorBox message={error} />
          </div>
        )}
        {!snippet && !error && (
          <div className="p-3">
            <Spinner label="Loading code" />
          </div>
        )}
        {snippet && (
          <pre className="text-xs leading-5">
            {snippet.lines.map((line, i) => {
              const n = snippet.startLine + i;
              const hit = n >= target.start && n <= target.end;
              return (
                <div key={n} className={`flex ${hit ? "bg-amber-100 dark:bg-amber-950/60" : ""}`}>
                  <span className="w-12 shrink-0 select-none pr-3 text-right text-slate-400">{n}</span>
                  <code className="whitespace-pre pr-3 font-mono">{line || " "}</code>
                </div>
              );
            })}
          </pre>
        )}
      </div>
    </aside>
  );
}
