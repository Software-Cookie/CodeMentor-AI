// Sign-in / registration screen. On success the session (JWT + email + role) is stored and the app opens.
import { useState, type FormEvent } from "react";
import { api, saveSession } from "../lib/api";
import type { Session } from "../lib/types";
import { Button, ErrorBox, inputClass } from "./ui";

// Login or register form.
export function Login({ onLogin }: { onLogin: (s: Session) => void }) {
  const [mode, setMode] = useState<"login" | "register">("login");
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  // Submits credentials to /api/auth/login or /api/auth/register.
  async function submit(e: FormEvent) {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      const session = await api<Session>(`/api/auth/${mode}`, { body: { email, password } });
      saveSession(session);
      onLogin(session);
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <main className="flex min-h-full items-center justify-center px-4 py-12">
      <div className="w-full max-w-sm">
        <div className="mb-8 text-center">
          <div className="mx-auto mb-3 flex h-12 w-12 items-center justify-center rounded-2xl bg-brand-600 font-mono text-lg font-bold text-white">{"</>"}</div>
          <h1 className="text-2xl font-semibold">CodeMentor AI</h1>
          <p className="mt-1 text-sm text-slate-500">Grounded answers about your code, with file and line citations.</p>
        </div>
        <form onSubmit={submit} className="space-y-3 rounded-xl border border-slate-200 bg-white p-6 shadow-sm dark:border-slate-800 dark:bg-slate-900">
          <label className="block text-sm">
            <span className="mb-1 block font-medium">Email</span>
            <input className={inputClass} type="email" autoComplete="email" required value={email} onChange={(e) => setEmail(e.target.value)} />
          </label>
          <label className="block text-sm">
            <span className="mb-1 block font-medium">Password</span>
            <input
              className={inputClass}
              type="password"
              autoComplete={mode === "login" ? "current-password" : "new-password"}
              minLength={8}
              required
              value={password}
              onChange={(e) => setPassword(e.target.value)}
            />
          </label>
          <ErrorBox message={error} />
          <Button type="submit" disabled={busy} className="w-full">
            {busy ? "Please wait..." : mode === "login" ? "Sign in" : "Create account"}
          </Button>
          <button
            type="button"
            className="w-full text-center text-sm text-brand-600 hover:underline"
            onClick={() => setMode(mode === "login" ? "register" : "login")}
          >
            {mode === "login" ? "No account yet? Register" : "Already registered? Sign in"}
          </button>
        </form>
      </div>
    </main>
  );
}
