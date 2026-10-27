// Unit tests for the frontend's pure logic: SSE parsing across chunk boundaries and citation linking.
import { describe, expect, it } from "vitest";
import { SseParser } from "./sse";
import { fileName, linkifyCitations, parseCiteHref } from "./citations";

describe("SseParser", () => {
  // Events split across network chunks are reassembled; comments and CRLF are handled.
  it("parses events across chunk boundaries", () => {
    const p = new SseParser();
    expect(p.push("event:meta\nda")).toEqual([]);
    expect(p.push('ta:{"a":1}\n\n:keep-alive\n\nevent:token\r\ndata:{"t":"Hi"}\r\n\r\n')).toEqual([
      { event: "meta", data: '{"a":1}' },
      { event: "token", data: '{"t":"Hi"}' },
    ]);
  });

  // A CRLF split across chunks is still a single line break.
  it("handles CRLF split across chunks", () => {
    const p = new SseParser();
    expect(p.push("data: x\r")).toEqual([]);
    expect(p.push("\ndata: y\r\n\r\n")).toEqual([{ event: "message", data: "x\ny" }]);
  });

  // Multiple data lines are joined and the default event name is "message".
  it("joins multi-line data", () => {
    expect(new SseParser().push("data: a\ndata: b\n\n")).toEqual([{ event: "message", data: "a\nb" }]);
  });
});

describe("citations", () => {
  // Citations become cite: links that round-trip back to their target.
  it("links and parses citations", () => {
    const md = linkifyCitations("See [src/main/A.java:L10-L42] and [B.java:L7].");
    expect(md).toBe("See [src/main/A.java:L10-L42](cite:src%2Fmain%2FA.java:10:42) and [B.java:L7](cite:B.java:7:7).");
    expect(parseCiteHref("cite:src%2Fmain%2FA.java:10:42")).toEqual({ path: "src/main/A.java", start: 10, end: 42 });
    expect(parseCiteHref("https://example.com")).toBeNull();
    expect(parseCiteHref("cite:bad")).toBeNull();
    expect(fileName("a/b/Owner.java")).toBe("Owner.java");
  });

  // Unverified citations are left untouched.
  it("ignores non-citations", () => {
    expect(linkifyCitations("[unverified citation]")).toBe("[unverified citation]");
  });
});
