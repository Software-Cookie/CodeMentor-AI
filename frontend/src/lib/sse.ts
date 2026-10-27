// Server-Sent Events over fetch(). The browser's EventSource cannot send POST bodies or an Authorization header,
// so we read the response stream ourselves and parse the SSE wire format incrementally.
import { API_URL, authHeaders, toApiError } from "./api";

export interface SseEvent {
  event: string;
  data: string;
}

// Incremental SSE parser: feed text chunks, get complete events (blocks separated by a blank line).
export class SseParser {
  private buffer = "";
  private pendingCR = false;

  // Adds a chunk of text and returns every event completed by it.
  push(chunk: string): SseEvent[] {
    // A "\r\n" split across two chunks must not become two line breaks, so a trailing "\r" waits for the next chunk.
    let text = this.pendingCR ? "\r" + chunk : chunk;
    this.pendingCR = text.endsWith("\r");
    if (this.pendingCR) {
      text = text.slice(0, -1);
    }
    this.buffer += text.replace(/\r\n?/g, "\n");
    const events: SseEvent[] = [];
    let boundary = this.buffer.indexOf("\n\n");
    while (boundary >= 0) {
      const block = this.buffer.slice(0, boundary);
      this.buffer = this.buffer.slice(boundary + 2);
      const parsed = parseBlock(block);
      if (parsed) {
        events.push(parsed);
      }
      boundary = this.buffer.indexOf("\n\n");
    }
    return events;
  }
}

// Parses one event block ("event:x\ndata:{...}"); multiple data lines are joined with newlines.
function parseBlock(block: string): SseEvent | null {
  let event = "message";
  const data: string[] = [];
  for (const line of block.split("\n")) {
    if (line === "" || line.startsWith(":")) {
      continue;
    }
    const colon = line.indexOf(":");
    const field = colon < 0 ? line : line.slice(0, colon);
    let value = colon < 0 ? "" : line.slice(colon + 1);
    if (value.startsWith(" ")) {
      value = value.slice(1);
    }
    if (field === "event") {
      event = value;
    } else if (field === "data") {
      data.push(value);
    }
  }
  return data.length > 0 ? { event, data: data.join("\n") } : null;
}

// POSTs JSON and invokes onEvent for every SSE event until the stream ends or the signal aborts.
export async function postSse(path: string, body: unknown, onEvent: (e: SseEvent) => void, signal?: AbortSignal): Promise<void> {
  const response = await fetch(`${API_URL}${path}`, {
    method: "POST",
    headers: authHeaders({ "Content-Type": "application/json", Accept: "text/event-stream" }),
    body: JSON.stringify(body),
    signal,
  });
  if (!response.ok || !response.body) {
    throw await toApiError(response);
  }
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  const parser = new SseParser();
  for (;;) {
    const { value, done } = await reader.read();
    if (done) {
      break;
    }
    for (const event of parser.push(decoder.decode(value, { stream: true }))) {
      onEvent(event);
    }
  }
  for (const event of parser.push(decoder.decode() + "\n\n")) {
    onEvent(event);
  }
}
