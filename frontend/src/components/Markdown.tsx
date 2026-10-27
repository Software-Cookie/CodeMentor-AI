// Renders model answers as GitHub-flavoured Markdown. Citations become buttons that open the code panel.
// Only http(s)/mailto links and our private "cite:" links are allowed (model output is untrusted).
import ReactMarkdown, { defaultUrlTransform } from "react-markdown";
import remarkGfm from "remark-gfm";
import { linkifyCitations, parseCiteHref, type CitationTarget } from "../lib/citations";

// Markdown answer with clickable citations.
export function Markdown({ text, onCite }: { text: string; onCite?: (target: CitationTarget) => void }) {
  return (
    <div className="prose-answer text-sm">
      <ReactMarkdown
        remarkPlugins={[remarkGfm]}
        urlTransform={(url) => (url.startsWith("cite:") ? url : defaultUrlTransform(url))}
        components={{
          a({ href, children }) {
            const target = parseCiteHref(href);
            if (target) {
              return (
                <button
                  type="button"
                  onClick={() => onCite?.(target)}
                  className="mx-0.5 rounded bg-brand-50 px-1 font-mono text-[0.8em] text-brand-700 hover:bg-brand-100 dark:bg-blue-950 dark:text-blue-300"
                  title="Open the cited lines"
                >
                  {children}
                </button>
              );
            }
            return (
              <a href={href} target="_blank" rel="noreferrer noopener" className="text-brand-600 underline">
                {children}
              </a>
            );
          },
        }}
      >
        {linkifyCitations(text)}
      </ReactMarkdown>
    </div>
  );
}
