// Grounded chat with token streaming (SSE). Each answer shows validated citations (click to open the code),
// the retrieved sources, which provider answered, whether it came from the semantic cache, and stage timings.
import { useEffect, useRef, useState, type FormEvent } from "react";
import type { CitationTarget } from "../lib/citations";
import { fileName } from "../lib/citations";
import { postSse } from "../lib/sse";
import type { ChatAnswer, Repo, SourceRef } from "../lib/types";
import { CodePanel } from "./CodePanel";
import { Markdown } from "./Markdown";
import { Badge, Button, ErrorBox, inputClass } from "./ui";

interface Turn {
  id: number;
  role: "user" | "assistant";
  text: string;
  sources?: SourceRef[];
  answer?: ChatAnswer;
  streaming?: boolean;
  error?: string;
}

const EXAMPLES = [
  "How are owners searched by last name?",
  "What validation happens when a new pet is added?",
  "Where is the database configured and how do I switch to MySQL?",
];

// Chat view for one repository.
export function Chat({ repo }: { repo: Repo }) {
  const [turns, setTurns] = useState<Turn[]>([]);
  const [question, setQuestion] = useState("");
  const [conversationId, setConversationId] = useState<string | null>(null);
  const [target, setTarget] = useState<CitationTarget | null>(null);
  const [busy, setBusy] = useState(false);
  const abortRef = useRef<AbortController | null>(null);
  const bottomRef = useRef<HTMLDivElement>(null);

  // New repository => new conversation.
  useEffect(() => {
    abortRef.current?.abort();
    setTurns([]);
    setConversationId(null);
    setTarget(null);
  }, [repo.id]);

  // Keep the latest message in view.
  useEffect(() => {
    bottomRef.current?.scrollIntoView({ behavior: "smooth", block: "end" });
  }, [turns]);

  // Updates the assistant turn with the given id.
  function patch(id: number, change: Partial<Turn> | ((t: Turn) => Partial<Turn>)) {
    setTurns((all) => all.map((t) => (t.id === id ? { ...t, ...(typeof change === "function" ? change(t) : change) } : t)));
  }

  // Sends the question and streams the answer.
  async function ask(e?: FormEvent, preset?: string) {
    e?.preventDefault();
    const q = (preset ?? question).trim();
    if (!q || busy) {
      return;
    }
    const userId = Date.now();
    const botId = userId + 1;
    setTurns((all) => [...all, { id: userId, role: "user", text: q }, { id: botId, role: "assistant", text: "", streaming: true }]);
    setQuestion("");
    setBusy(true);
    const controller = new AbortController();
    abortRef.current = controller;
    try {
      await postSse(
        "/api/chat/stream",
        { repoId: repo.id, question: q, conversationId },
        (event) => {
          const data = JSON.parse(event.data);
          if (event.event === "meta") {
            setConversationId(data.conversationId);
            patch(botId, { sources: data.sources });
          } else if (event.event === "token") {
            patch(botId, (t) => ({ text: t.text + data.t }));
          } else if (event.event === "done") {
            patch(botId, { text: data.answer, answer: data as ChatAnswer, streaming: false });
          } else if (event.event === "error") {
            patch(botId, { error: data.message, streaming: false });
          }
        },
        controller.signal,
      );
    } catch (err) {
      if ((err as Error).name !== "AbortError") {
        patch(botId, { error: (err as Error).message, streaming: false });
      }
    } finally {
      patch(botId, { streaming: false });
      setBusy(false);
    }
  }

  // Starts a fresh conversation.
  function reset() {
    abortRef.current?.abort();
    setTurns([]);
    setConversationId(null);
    setTarget(null);
  }

  return (
    <div className="grid h-[calc(100vh-9rem)] min-h-[32rem] gap-4 lg:grid-cols-5">
      <div className="flex min-h-0 flex-col rounded-xl border border-slate-200 bg-white dark:border-slate-800 dark:bg-slate-900 lg:col-span-3">
        <header className="flex items-center justify-between border-b border-slate-200 px-4 py-2 dark:border-slate-800">
          <div className="min-w-0">
            <p className="truncate text-sm font-semibold">{repo.name}</p>
            <p className="text-xs text-slate-500">{repo.chunkCount} chunks indexed</p>
          </div>
          <Button variant="ghost" onClick={reset} disabled={turns.length === 0}>
            New chat
          </Button>
        </header>
        <div className="min-h-0 flex-1 space-y-4 overflow-y-auto p-4">
          {turns.length === 0 && (
            <div className="space-y-3 py-8 text-center">
              <p className="text-sm text-slate-500">Ask anything about this repository. Answers cite exact files and lines.</p>
              <div className="flex flex-wrap justify-center gap-2">
                {EXAMPLES.map((ex) => (
                  <button key={ex} onClick={() => void ask(undefined, ex)} className="rounded-full border border-slate-300 px-3 py-1 text-xs hover:bg-slate-100 dark:border-slate-700 dark:hover:bg-slate-800">
                    {ex}
                  </button>
                ))}
              </div>
            </div>
          )}
          {turns.map((t) =>
            t.role === "user" ? (
              <div key={t.id} className="ml-auto max-w-[85%] rounded-2xl rounded-br-sm bg-brand-600 px-4 py-2 text-sm text-white">
                {t.text}
              </div>
            ) : (
              <div key={t.id} className="max-w-[95%] rounded-2xl rounded-bl-sm border border-slate-200 bg-slate-50 px-4 py-3 dark:border-slate-800 dark:bg-slate-950">
                {t.text ? <Markdown text={t.text} onCite={setTarget} /> : t.streaming ? <span className="text-sm text-slate-500">Searching the repository...</span> : null}
                {t.streaming && t.text && <span className="ml-1 inline-block h-4 w-1.5 animate-pulse bg-brand-500 align-middle" />}
                <ErrorBox message={t.error ?? null} />
                {t.answer && (
                  <div className="mt-3 flex flex-wrap items-center gap-2 border-t border-slate-200 pt-2 dark:border-slate-800">
                    {t.answer.cached && <Badge tone="green">cache hit {t.answer.cacheSimilarity ? `(${t.answer.cacheSimilarity.toFixed(3)})` : ""}</Badge>}
                    {t.answer.provider && <Badge tone="blue">{t.answer.provider}</Badge>}
                    {t.answer.citations.length > 0 && (
                      <Badge tone={t.answer.citations.every((c) => c.valid) ? "green" : "amber"}>
                        {t.answer.citations.filter((c) => c.valid).length}/{t.answer.citations.length} citations verified
                      </Badge>
                    )}
                    {t.answer.timingsMs &&
                      Object.entries(t.answer.timingsMs).map(([stage, ms]) => (
                        <Badge key={stage}>
                          {stage} {ms} ms
                        </Badge>
                      ))}
                  </div>
                )}
              </div>
            ),
          )}
          <div ref={bottomRef} />
        </div>
        <form onSubmit={(e) => void ask(e)} className="flex gap-2 border-t border-slate-200 p-3 dark:border-slate-800">
          <input className={inputClass} placeholder="Ask about the code..." value={question} onChange={(e) => setQuestion(e.target.value)} maxLength={2000} />
          {busy ? (
            <Button type="button" variant="ghost" onClick={() => abortRef.current?.abort()}>
              Stop
            </Button>
          ) : (
            <Button type="submit" disabled={!question.trim()}>
              Send
            </Button>
          )}
        </form>
      </div>
      <div className="min-h-0 lg:col-span-2">
        {target ? (
          <CodePanel repoId={repo.id} target={target} onClose={() => setTarget(null)} />
        ) : (
          <SourcesList turns={turns} onOpen={setTarget} />
        )}
      </div>
    </div>
  );
}

// The sources retrieved for the latest answer.
function SourcesList({ turns, onOpen }: { turns: Turn[]; onOpen: (t: CitationTarget) => void }) {
  const last = [...turns].reverse().find((t) => t.role === "assistant" && t.sources);
  return (
    <aside className="h-full overflow-y-auto rounded-xl border border-slate-200 bg-white p-3 dark:border-slate-800 dark:bg-slate-900">
      <h3 className="mb-2 text-sm font-semibold">Retrieved sources</h3>
      {!last?.sources?.length && <p className="text-xs text-slate-500">Sources used for the latest answer appear here. Click a citation in an answer to open the code.</p>}
      <ul className="space-y-1">
        {last?.sources?.map((s) => (
          <li key={s.chunkId}>
            <button
              onClick={() => onOpen({ path: s.path, start: s.startLine, end: s.endLine })}
              className="w-full rounded-lg px-2 py-1.5 text-left hover:bg-slate-100 dark:hover:bg-slate-800"
            >
              <span className="block truncate font-mono text-xs">
                {fileName(s.path)}:{s.startLine}-{s.endLine}
              </span>
              {s.symbol && <span className="block truncate text-xs text-slate-500">{s.symbol}</span>}
            </button>
          </li>
        ))}
      </ul>
    </aside>
  );
}
