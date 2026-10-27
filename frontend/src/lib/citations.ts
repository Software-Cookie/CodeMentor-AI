// Turns "[path:L10-L42]" citations in model answers into clickable Markdown links with a private "cite:" scheme,
// which the Markdown renderer maps to the citations side panel instead of navigating.

export interface CitationTarget {
  path: string;
  start: number;
  end: number;
}

// Same grammar the backend's CitationValidator accepts: [path:L10-L42], [path:L10-42], [path:L10].
const CITATION = /\[([A-Za-z0-9_./@+\- ]+?):L(\d+)(?:\s*-\s*L?(\d+))?\]/g;

// Replaces every citation with a Markdown link whose href encodes the target.
export function linkifyCitations(markdown: string): string {
  return markdown.replace(CITATION, (_match, path: string, start: string, end?: string) => {
    const s = Number(start);
    const e = end ? Number(end) : s;
    const label = `${path.trim()}:L${s}${e !== s ? `-L${e}` : ""}`;
    return `[${label.replace(/[[\]]/g, "")}](cite:${encodeURIComponent(path.trim())}:${s}:${e})`;
  });
}

// Parses a "cite:" href back into a target, or null if it is not one of ours.
export function parseCiteHref(href: string | undefined): CitationTarget | null {
  if (!href || !href.startsWith("cite:")) {
    return null;
  }
  const rest = href.slice(5);
  const lastColon = rest.lastIndexOf(":");
  const middleColon = rest.lastIndexOf(":", lastColon - 1);
  if (middleColon < 0) {
    return null;
  }
  const start = Number(rest.slice(middleColon + 1, lastColon));
  const end = Number(rest.slice(lastColon + 1));
  if (!Number.isInteger(start) || !Number.isInteger(end) || start < 1) {
    return null;
  }
  return { path: decodeURIComponent(rest.slice(0, middleColon)), start, end: Math.max(start, end) };
}

// Short display name for a path ("src/main/java/a/b/Owner.java" -> "Owner.java").
export function fileName(path: string): string {
  return path.slice(path.lastIndexOf("/") + 1);
}
