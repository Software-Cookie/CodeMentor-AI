// Agent investigation view: runs the tool-using agent and shows the full trace (tool, arguments, latency,
// tokens, result preview) next to the cited answer. Past runs can be reopened.
import { useCallback, useEffect, useState, type FormEvent } from "react";
import { api } from "../lib/api";
import type { CitationTarget } from "../lib/citations";
import type { AgentResult, AgentRun, AgentStep, Repo } from "../lib/types";
import { CodePanel } from "./CodePanel";
import { Markdown } from "./Markdown";
import { Badge, Button, Card, ErrorBox, inputClass, Spinner } from "./ui";

// Agent run form, answer and trace.
export function AgentView({ repo }: { repo: Repo }) {
  const [question, setQuestion] = useState("Where is user input validated, and is any validation missing?");
  const [result, setResult] = useState<{ answer: string; status: string; steps: AgentStep[]; tokens: number; provider?: string } | null>(null);
  const [runs, setRuns] = useState<AgentRun[]>([]);
  const [target, setTarget] = useState<CitationTarget | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  // Loads the caller's recent runs.
  const loadRuns = useCallback(async () => {
    setRuns(await api<AgentRun[]>("/api/agent/runs"));
  }, []);

  // Initial load.
  useEffect(() => {
    loadRuns().catch(() => undefined);
  }, [loadRuns]);

  // POST /api/agent/run (blocking; the agent may take several LLM round trips).
  async function run(e: FormEvent) {
    e.preventDefault();
    setBusy(true);
    setError(null);
    setResult(null);
    setTarget(null);
    try {
      const r = await api<AgentResult>("/api/agent/run", { body: { repoId: repo.id, question } });
      setResult({ answer: r.answer, status: r.status, steps: r.steps, tokens: r.promptTokens + r.completionTokens, provider: r.provider });
      await loadRuns();
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  }

  // Reopens a stored run with its trace.
  async function open(id: number) {
    setError(null);
    try {
      const data = await api<{ run: AgentRun; steps: AgentStep[] }>(`/api/agent/runs/${id}`);
      setResult({
        answer: data.run.answer ?? "(no answer)",
        status: data.run.status,
        steps: data.steps,
        tokens: data.run.promptTokens + data.run.completionTokens,
        provider: data.run.provider,
      });
      setQuestion(data.run.question);
    } catch (err) {
      setError((err as Error).message);
    }
  }

  return (
    <div className="grid gap-4 lg:grid-cols-5">
      <div className="space-y-4 lg:col-span-3">
        <Card title={`Investigate ${repo.name}`}>
          <form onSubmit={run} className="space-y-3">
            <textarea className={`${inputClass} min-h-24`} value={question} onChange={(e) => setQuestion(e.target.value)} maxLength={4000} />
            <div className="flex items-center gap-3">
              <Button type="submit" disabled={busy || !question.trim()}>
                Run agent
              </Button>
              {busy && <Spinner label="The agent is searching, reading files and reasoning..." />}
            </div>
          </form>
        </Card>
        <ErrorBox message={error} />
        {result && (
          <>
            <Card
              title="Answer"
              actions={
                <>
                  <Badge tone={result.status === "COMPLETED" ? "green" : "amber"}>{result.status}</Badge>
                  {result.provider && <Badge tone="blue">{result.provider}</Badge>}
                  <Badge>{result.tokens} tokens</Badge>
                </>
              }
            >
              <Markdown text={result.answer} onCite={setTarget} />
            </Card>
            <Card title={`Trace (${result.steps.length} steps)`}>
              <ol className="space-y-2">
                {result.steps.map((s, i) => (
                  <li key={`${s.stepNo}-${i}`} className="rounded-lg border border-slate-200 p-2 text-xs dark:border-slate-800">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="font-semibold">#{s.stepNo}</span>
                      <Badge tone={s.kind === "TOOL" ? "blue" : s.kind === "ANSWER" ? "green" : "red"}>{s.kind}</Badge>
                      {s.toolName && <span className="font-mono">{s.toolName}</span>}
                      <span className="text-slate-500">{s.latencyMs} ms</span>
                      {s.promptTokens + s.completionTokens > 0 && (
                        <span className="text-slate-500">
                          {s.promptTokens} in / {s.completionTokens} out tokens
                        </span>
                      )}
                    </div>
                    {s.arguments && <pre className="mt-1 overflow-x-auto rounded bg-slate-100 p-1.5 font-mono dark:bg-slate-950">{s.arguments}</pre>}
                    {s.resultPreview && (
                      <details className="mt-1">
                        <summary className="cursor-pointer text-slate-500">Result preview</summary>
                        <pre className="mt-1 max-h-48 overflow-auto whitespace-pre-wrap rounded bg-slate-100 p-1.5 font-mono dark:bg-slate-950">{s.resultPreview}</pre>
                      </details>
                    )}
                  </li>
                ))}
              </ol>
            </Card>
          </>
        )}
      </div>
      <div className="space-y-4 lg:col-span-2">
        {target && (
          <div className="h-[28rem]">
            <CodePanel repoId={repo.id} target={target} onClose={() => setTarget(null)} />
          </div>
        )}
        <Card title="Recent runs">
          {runs.length === 0 && <p className="text-xs text-slate-500">No runs yet.</p>}
          <ul className="space-y-1">
            {runs.map((r) => (
              <li key={r.id}>
                <button onClick={() => void open(r.id)} className="w-full rounded-lg px-2 py-1.5 text-left text-xs hover:bg-slate-100 dark:hover:bg-slate-800">
                  <span className="block truncate font-medium">{r.question}</span>
                  <span className="text-slate-500">
                    {r.status} - {r.steps} steps - {new Date(r.createdAt).toLocaleString()}
                  </span>
                </button>
              </li>
            ))}
          </ul>
        </Card>
      </div>
    </div>
  );
}
