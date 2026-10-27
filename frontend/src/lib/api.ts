// HTTP client for the CodeMentor AI backend: base URL from VITE_API_URL, bearer token from the stored session,
// RFC 7807 problem-detail errors turned into readable messages, and automatic logout on 401.
import type { Session } from "./types";

export const API_URL: string =
  ((import.meta.env.VITE_API_URL as string | undefined) ?? "").replace(/\/$/, "") || "http://localhost:8088";

const SESSION_KEY = "codementor.session";

// Error carrying the HTTP status and the server's safe message.
export class ApiError extends Error {
  readonly status: number;

  // Creates an error with status and message.
  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}

// Reads the saved session (null when absent or storage is unavailable).
export function loadSession(): Session | null {
  try {
    const raw = localStorage.getItem(SESSION_KEY);
    return raw ? (JSON.parse(raw) as Session) : null;
  } catch {
    return null;
  }
}

// Saves the session after login/registration.
export function saveSession(session: Session): void {
  try {
    localStorage.setItem(SESSION_KEY, JSON.stringify(session));
  } catch {
    // storage unavailable (private mode): the session lives only in memory for this tab
  }
}

// Removes the session (logout or expired token).
export function clearSession(): void {
  try {
    localStorage.removeItem(SESSION_KEY);
  } catch {
    // ignore
  }
}

// Listeners notified when the server rejects the token, so the app can return to the login screen.
const unauthorizedListeners = new Set<() => void>();

// Registers a callback for 401 responses; returns an unsubscribe function.
export function onUnauthorized(listener: () => void): () => void {
  unauthorizedListeners.add(listener);
  return () => unauthorizedListeners.delete(listener);
}

// Builds request headers including the bearer token.
export function authHeaders(extra: Record<string, string> = {}): Record<string, string> {
  const session = loadSession();
  return session ? { ...extra, Authorization: `Bearer ${session.token}` } : extra;
}

// Converts a non-2xx response into an ApiError with the best available message.
export async function toApiError(response: Response): Promise<ApiError> {
  if (response.status === 401) {
    clearSession();
    unauthorizedListeners.forEach((l) => l());
  }
  let message = `${response.status} ${response.statusText}`;
  try {
    const body = await response.json();
    message = body.detail || body.title || message;
  } catch {
    // body was not JSON
  }
  if (response.status === 429) {
    const retry = response.headers.get("Retry-After");
    message = `Rate limit reached${retry ? `, retry in ${retry}s` : ""}. ${message}`;
  }
  return new ApiError(response.status, message);
}

// Performs a JSON request and returns the parsed body (undefined for 204).
export async function api<T>(path: string, options: { method?: string; body?: unknown; form?: FormData } = {}): Promise<T> {
  const headers = authHeaders(options.form ? {} : { "Content-Type": "application/json", Accept: "application/json" });
  const response = await fetch(`${API_URL}${path}`, {
    method: options.method ?? (options.body || options.form ? "POST" : "GET"),
    headers,
    body: options.form ?? (options.body === undefined ? undefined : JSON.stringify(options.body)),
  });
  if (!response.ok) {
    throw await toApiError(response);
  }
  if (response.status === 204) {
    return undefined as T;
  }
  return (await response.json()) as T;
}
