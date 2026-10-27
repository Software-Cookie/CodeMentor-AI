// Repository manager: add a public GitHub repo, upload PDF/DOCX/MD/TXT documents, watch ingestion progress,
// re-index (only changed files are re-embedded) and delete.
import { useCallback, useEffect, useRef, useState, type FormEvent } from "react";
import { api } from "../lib/api";
import type { IngestionJob, Repo, Session } from "../lib/types";
import { Badge, Button, Card, ErrorBox, inputClass, Spinner } from "./ui";

const POLL_MS = 2000;

// Maps repo status to a badge colour.
function statusTone(status: Repo["status"]): "green" | "amber" | "red" | "slate" {
  return status === "READY" ? "green" : status === "INDEXING" ? "amber" : status === "FAILED" ? "red" : "slate";
}

// The repository list plus add/upload forms.
export function RepoManager({ session, repos, reload, onOpen }: { session: Session; repos: Repo[]; reload: () => Promise<void>; onOpen: (repo: Repo) => void }) {
  const [url, setUrl] = useState("");
  const [ref, setRef] = useState("");
  const [collection, setCollection] = useState("");
  const [files, setFiles] = useState<FileList | null>(null);
  const [jobs, setJobs] = useState<Record<number, IngestionJob>>({});
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const fileInput = useRef<HTMLInputElement>(null);

  // Loads the latest job of every repository that is still indexing.
  const refreshJobs = useCallback(async () => {
    const active = repos.filter((r) => r.status === "INDEXING" || r.status === "NEW");
    const entries = await Promise.all(
      active.map(async (r) => {
        const list = await api<IngestionJob[]>(`/api/repos/${r.id}/jobs`);
        return [r.id, list[0]] as const;
      }),
    );
    setJobs((prev) => {
      const next = { ...prev };
      for (const [id, job] of entries) {
        if (job) {
          next[id] = job;
        }
      }
      return next;
    });
    if (entries.some(([, job]) => job && (job.status === "SUCCEEDED" || job.status === "FAILED"))) {
      await reload();
    }
  }, [repos, reload]);

  // Polls while anything is indexing.
  useEffect(() => {
    if (!repos.some((r) => r.status === "INDEXING" || r.status === "NEW")) {
      return;
    }
    const timer = setInterval(() => {
      refreshJobs().catch(() => undefined);
    }, POLL_MS);
    refreshJobs().catch(() => undefined);
    return () => clearInterval(timer);
  }, [repos, refreshJobs]);

  // Runs an action with shared busy/error handling.
  async function run(action: () => Promise<unknown>) {
    setBusy(true);
    setError(null);
    try {
      await action();
      await reload();
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  }

  // POST /api/repos/github.
  function addGithub(e: FormEvent) {
    e.preventDefault();
    void run(async () => {
      await api("/api/repos/github", { body: { url: url.trim(), ref: ref.trim() || null } });
      setUrl("");
      setRef("");
    });
  }

  // POST /api/repos/upload (multipart).
  function upload(e: FormEvent) {
    e.preventDefault();
    if (!files || files.length === 0) {
      setError("Choose at least one file");
      return;
    }
    const form = new FormData();
    form.append("name", collection.trim() || "documents");
    Array.from(files).forEach((f) => form.append("files", f));
    void run(async () => {
      await api("/api/repos/upload", { form });
      setFiles(null);
      if (fileInput.current) {
        fileInput.current.value = "";
      }
    });
  }

  return (
    <div className="grid gap-4 lg:grid-cols-3">
      <div className="space-y-4 lg:col-span-1">
        <Card title="Add a GitHub repository">
          <form onSubmit={addGithub} className="space-y-3">
            <input className={inputClass} placeholder="https://github.com/owner/repo" value={url} onChange={(e) => setUrl(e.target.value)} required />
            <input className={inputClass} placeholder="Branch, tag or commit (optional)" value={ref} onChange={(e) => setRef(e.target.value)} />
            <Button type="submit" disabled={busy} className="w-full">
              Index repository
            </Button>
          </form>
        </Card>
        <Card title="Upload documents">
          <form onSubmit={upload} className="space-y-3">
            <input className={inputClass} placeholder="Collection name, e.g. handbook" value={collection} onChange={(e) => setCollection(e.target.value)} />
            <input
              ref={fileInput}
              type="file"
              multiple
              accept=".pdf,.docx,.md,.markdown,.txt"
              onChange={(e) => setFiles(e.target.files)}
              className="block w-full text-sm file:mr-3 file:rounded-lg file:border-0 file:bg-brand-50 file:px-3 file:py-2 file:text-brand-700"
            />
            <Button type="submit" disabled={busy} variant="ghost" className="w-full">
              Upload and index
            </Button>
          </form>
        </Card>
        <ErrorBox message={error} />
      </div>

      <Card title={`Repositories (${repos.length})`} className="lg:col-span-2" actions={busy ? <Spinner /> : null}>
        {repos.length === 0 && <p className="text-sm text-slate-500">No repositories yet. Add a public GitHub repository to get started.</p>}
        <ul className="divide-y divide-slate-200 dark:divide-slate-800">
          {repos.map((repo) => {
            const job = jobs[repo.id];
            const pct = job && job.totalFiles > 0 ? Math.round((job.processedFiles * 100) / job.totalFiles) : 0;
            // Users see their own repos plus shared demo repos; only their own (or any, for admins) are editable.
            const canEdit = session.role === "ADMIN" || !repo.shared;
            return (
              <li key={repo.id} className="flex flex-col gap-2 py-3 sm:flex-row sm:items-center sm:justify-between">
                <div className="min-w-0">
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="truncate font-medium">{repo.name}</span>
                    <Badge tone={statusTone(repo.status)}>{repo.status}</Badge>
                    {repo.shared && <Badge tone="blue">demo</Badge>}
                  </div>
                  <p className="mt-0.5 text-xs text-slate-500">
                    {repo.fileCount} files - {repo.chunkCount} chunks - index v{repo.indexVersion}
                    {repo.commitSha ? ` - ${repo.commitSha.slice(0, 7)}` : ""}
                  </p>
                  {(repo.status === "INDEXING" || repo.status === "NEW") && job && (
                    <div className="mt-2 w-64 max-w-full">
                      <div className="h-1.5 rounded-full bg-slate-200 dark:bg-slate-800">
                        <div className="h-1.5 rounded-full bg-brand-600 transition-all" style={{ width: `${pct}%` }} />
                      </div>
                      <p className="mt-1 text-xs text-slate-500">
                        {job.processedFiles}/{job.totalFiles} files, {job.chunksCreated} chunks ({job.skippedFiles} unchanged)
                      </p>
                    </div>
                  )}
                  {job?.status === "FAILED" && job.errorMessage && <p className="mt-1 text-xs text-red-600">{job.errorMessage}</p>}
                </div>
                <div className="flex shrink-0 gap-2">
                  <Button onClick={() => onOpen(repo)} disabled={repo.chunkCount === 0}>
                    Ask
                  </Button>
                  {canEdit && repo.source === "GITHUB" && (
                    <Button variant="ghost" disabled={busy || repo.status === "INDEXING"} onClick={() => void run(() => api(`/api/repos/${repo.id}/reindex`, { method: "POST" }))}>
                      Re-index
                    </Button>
                  )}
                  {canEdit && (
                    <Button
                      variant="danger"
                      disabled={busy || repo.status === "INDEXING"}
                      onClick={() => {
                        if (window.confirm(`Delete ${repo.name} and its index?`)) {
                          void run(() => api(`/api/repos/${repo.id}`, { method: "DELETE" }));
                        }
                      }}
                    >
                      Delete
                    </Button>
                  )}
                </div>
              </li>
            );
          })}
        </ul>
      </Card>
    </div>
  );
}
