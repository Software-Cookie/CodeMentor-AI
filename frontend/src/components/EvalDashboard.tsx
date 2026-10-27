// Evaluation dashboard: renders docs/eval/results.json (served by GET /api/eval/report) - retrieval quality per
// strategy, generation quality (LLM-as-judge), cached vs uncached latency, ingestion throughput and the CI gate.
import { useEffect, useState } from "react";
import { ApiError, api } from "../lib/api";
import type { EvalResults } from "../lib/types";
import { Badge, Card, ErrorBox, Spinner } from "./ui";

// Formats a 0..1 ratio.
const pct = (v: number) => v.toFixed(3);

// Horizontal bar for a 0..1 metric.
function Bar({ value, tone }: { value: number; tone: string }) {
  return (
    <div className="h-2 w-full rounded-full bg-slate-200 dark:bg-slate-800">
      <div className={`h-2 rounded-full ${tone}`} style={{ width: `${Math.max(0, Math.min(1, value)) * 100}%` }} />
    </div>
  );
}

// Dashboard page.
export function EvalDashboard() {
  const [data, setData] = useState<EvalResults | null>(null);
  const [error, setError] = useState<string | null>(null);

  // Loads the latest report once.
  useEffect(() => {
    api<EvalResults>("/api/eval/report")
      .then(setData)
      .catch((e: Error) =>
        setError(e instanceof ApiError && e.status === 404 ? "No evaluation report yet. Run ./gradlew eval to create one." : e.message),
      );
  }, []);

  if (error) {
    return <ErrorBox message={error} />;
  }
  if (!data) {
    return <Spinner label="Loading evaluation report" />;
  }
  const best = Math.max(...data.strategies.map((s) => s.recallAt5));
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center gap-2 text-sm text-slate-500">
        <span>
          {data.examples} questions over {data.repos.map((r) => r.slug).join(" and ")}
        </span>
        <span>- generated {new Date(data.generatedAt).toLocaleString()}</span>
        <Badge tone={data.gate.passed ? "green" : "red"}>CI gate {data.gate.passed ? "passed" : "failed"}</Badge>
      </div>

      <Card title="Retrieval quality by strategy">
        <div className="overflow-x-auto">
          <table className="w-full text-sm">
            <thead>
              <tr className="text-left text-xs uppercase text-slate-500">
                <th className="py-2 pr-4">Strategy</th>
                <th className="py-2 pr-4">Recall@5</th>
                <th className="py-2 pr-4">Recall@10</th>
                <th className="py-2 pr-4">MRR</th>
                <th className="py-2 pr-4">p50</th>
                <th className="py-2">p95</th>
              </tr>
            </thead>
            <tbody>
              {data.strategies.map((s) => (
                <tr key={s.strategy} className="border-t border-slate-200 dark:border-slate-800">
                  <td className="py-2 pr-4 font-medium">
                    {s.label} {s.recallAt5 === best && <Badge tone="green">best</Badge>}
                  </td>
                  <td className="w-40 py-2 pr-4">
                    <div className="flex items-center gap-2">
                      <span className="w-12 font-mono">{pct(s.recallAt5)}</span>
                      <Bar value={s.recallAt5} tone="bg-brand-600" />
                    </div>
                  </td>
                  <td className="py-2 pr-4 font-mono">{pct(s.recallAt10)}</td>
                  <td className="py-2 pr-4 font-mono">{pct(s.mrr)}</td>
                  <td className="py-2 pr-4 font-mono">{s.p50Ms} ms</td>
                  <td className="py-2 font-mono">{s.p95Ms} ms</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </Card>

      <div className="grid gap-4 md:grid-cols-3">
        <Card title="Generation (LLM-as-judge)">
          {data.generation ? (
            <dl className="space-y-2 text-sm">
              {(
                [
                  ["Faithfulness", data.generation.faithfulness],
                  ["Answer relevance", data.generation.relevance],
                  ["Citation accuracy", data.generation.citationAccuracy],
                  ["Cites an expected file", data.generation.expectedFileCitedRate],
                ] as const
              ).map(([label, v]) => (
                <div key={label}>
                  <div className="flex justify-between">
                    <dt>{label}</dt>
                    <dd className="font-mono">{pct(v)}</dd>
                  </div>
                  <Bar value={v} tone="bg-emerald-500" />
                </div>
              ))}
              <p className="text-xs text-slate-500">
                {data.generation.judged}/{data.generation.sample} judged - model {data.generation.provider}
              </p>
            </dl>
          ) : (
            <p className="text-sm text-slate-500">Not run (use --generation).</p>
          )}
        </Card>
        <Card title="Latency: cached vs uncached">
          {data.latency ? (
            <dl className="space-y-1 text-sm">
              <div className="flex justify-between">
                <dt>Uncached p50 / p95</dt>
                <dd className="font-mono">
                  {data.latency.uncachedP50Ms} / {data.latency.uncachedP95Ms} ms
                </dd>
              </div>
              <div className="flex justify-between">
                <dt>Cache hit p50 / p95</dt>
                <dd className="font-mono">
                  {data.latency.cachedP50Ms} / {data.latency.cachedP95Ms} ms
                </dd>
              </div>
              <div className="flex justify-between">
                <dt>Cache hit rate (repeats)</dt>
                <dd className="font-mono">{pct(data.latency.cacheHitRate)}</dd>
              </div>
            </dl>
          ) : (
            <p className="text-sm text-slate-500">Not measured in this run.</p>
          )}
        </Card>
        <Card title="Index">
          <dl className="space-y-1 text-sm">
            {data.repos.map((r) => (
              <div key={r.slug} className="flex justify-between gap-2">
                <dt className="truncate">{r.slug}</dt>
                <dd className="font-mono">{r.chunks} chunks</dd>
              </div>
            ))}
            <div className="flex justify-between">
              <dt>Ingestion throughput</dt>
              <dd className="font-mono">{data.ingestionChunksPerSecond ? `${data.ingestionChunksPerSecond.toFixed(1)}/s` : "n/a"}</dd>
            </div>
          </dl>
          <p className="mt-2 text-xs text-slate-500">{data.gate.message}</p>
        </Card>
      </div>
    </div>
  );
}
