"""Builds the CodeMentor AI master guide.

1. Concatenates docs/guide/parts/*.md (in file-name order) into docs/guide/CodeMentor_Build_Guide.md.
2. Converts Markdown to styled HTML (tables, syntax-highlighted code, table of contents, cover page).
   ```mermaid blocks become <pre class="mermaid"> elements rendered by Mermaid.js in the browser.
3. Prints the HTML to PDF with headless Chrome through Playwright, after all diagrams have rendered.
4. Writes docs/guide/CodeMentor_Build_Guide.pdf and copies it to the folder given by --copy-to (default: the
   author's interview-notes folder, skipped if it does not exist).

Requirements: Python 3.10+, `pip install markdown pygments playwright`, Google Chrome (or `playwright install chromium`).
Mermaid.js is taken from scripts/node_modules (npm --prefix scripts install mermaid@11.17.2) or downloaded once.
Run from the repository root:  python scripts/build_guide_pdf.py
"""
import argparse
import html
import pathlib
import re
import shutil
import sys
import urllib.request

import markdown
from playwright.sync_api import sync_playwright

ROOT = pathlib.Path(__file__).resolve().parent.parent
GUIDE = ROOT / "docs" / "guide"
PARTS = GUIDE / "parts"
MD_OUT = GUIDE / "CodeMentor_Build_Guide.md"
PDF_OUT = GUIDE / "CodeMentor_Build_Guide.pdf"
BUILD = ROOT / "build" / "guide"
HTML_OUT = BUILD / "CodeMentor_Build_Guide.html"
MERMAID_VERSION = "11.17.2"
MERMAID_LOCAL = ROOT / "scripts" / "node_modules" / "mermaid" / "dist" / "mermaid.min.js"
MERMAID_URL = f"https://cdn.jsdelivr.net/npm/mermaid@{MERMAID_VERSION}/dist/mermaid.min.js"
DEFAULT_COPY_TO = pathlib.Path(r"D:\Crack - Google or  Die\Projects_Explination_PDFs")
COPY_NAME = "CodeMentor_AI_Complete_Project_Guide.pdf"

CSS = """
@page { size: A4; margin: 16mm 14mm 18mm 14mm; }
* { box-sizing: border-box; }
body { font-family: 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; font-size: 10pt; line-height: 1.55; color: #1e293b; }
h1 { font-size: 24pt; color: #1d4ed8; margin: 0 0 10px; }
h2 { font-size: 17pt; color: #1e3a8a; border-bottom: 2px solid #1d4ed8; padding-bottom: 5px; margin-top: 0; page-break-before: always; }
h3 { font-size: 12.5pt; color: #1d4ed8; margin-top: 18px; margin-bottom: 6px; page-break-after: avoid; }
h4 { font-size: 11pt; color: #334155; margin-top: 14px; page-break-after: avoid; }
p, li { orphans: 3; widows: 3; margin: 4px 0 7px; }
ul, ol { padding-left: 22px; }
a { color: #1d4ed8; text-decoration: none; }
code { font-family: Consolas, 'Cascadia Code', monospace; font-size: 8.6pt; background: #f1f5f9; padding: 1px 4px; border-radius: 3px; }
pre { background: #f8fafc; border: 1px solid #cbd5e1; border-left: 4px solid #1d4ed8; border-radius: 5px; padding: 8px 12px;
      white-space: pre-wrap; word-break: break-word; font-size: 8.2pt; line-height: 1.4; page-break-inside: avoid; }
pre code { background: none; padding: 0; font-size: 8.2pt; }
.codehilite { background: #f8fafc; border-radius: 5px; margin: 8px 0 12px; }
.codehilite pre { margin: 0; }
table { border-collapse: collapse; width: 100%; margin: 10px 0 14px; font-size: 8.6pt; page-break-inside: avoid; }
th { background: #1e3a8a; color: #fff; text-align: left; padding: 5px 8px; border: 1px solid #1e3a8a; }
td { border: 1px solid #cbd5e1; padding: 5px 8px; vertical-align: top; }
tr:nth-child(even) td { background: #f8fafc; }
blockquote { border-left: 4px solid #3b82f6; background: #eff6ff; margin: 10px 0; padding: 6px 14px; }
pre.mermaid { background: #fff; border: 1px solid #e2e8f0; border-left: 4px solid #0ea5e9; text-align: center; page-break-inside: avoid; }
pre.mermaid svg { max-width: 100%; height: auto; }
.cover { height: 255mm; display: flex; flex-direction: column; justify-content: center; padding: 0 8mm; page-break-after: always; }
.cover .badge { display: inline-block; background: #dbeafe; color: #1e40af; font-size: 9.5pt; font-weight: 700; padding: 4px 12px;
                border-radius: 20px; letter-spacing: 1px; text-transform: uppercase; }
.cover .title { font-size: 40pt; font-weight: 800; color: #1d4ed8; margin-top: 18px; letter-spacing: -1px; }
.cover .subtitle { font-size: 14.5pt; color: #334155; margin-top: 12px; max-width: 170mm; line-height: 1.45; }
.cover .rule { width: 60mm; height: 4px; background: #1d4ed8; margin: 24px 0; }
.cover .grid { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; max-width: 165mm; font-size: 9.5pt; color: #475569; }
.cover .grid strong { display: block; color: #0f172a; font-size: 10.5pt; }
.toc h2 { page-break-before: always; }
.toc ul { list-style: none; padding-left: 16px; margin: 2px 0; }
.toc > ul > li { margin-top: 6px; font-weight: 600; }
.toc ul ul li { font-weight: 400; }
""" + "\n"

COVER = """
<div class="cover">
  <div><span class="badge">Master build guide &middot; interview edition</span></div>
  <div class="title">CodeMentor AI</div>
  <div class="subtitle">An agentic RAG platform in Java 21 / Spring Boot 3.5 / Spring AI 1.1: AST-aware ingestion,
  pgvector + BM25 hybrid retrieval with Reciprocal Rank Fusion and re-ranking, grounded answers with validated
  file-and-line citations, a tool-using agent, an MCP server, and an evaluation harness - built from an empty folder
  to a $0 production deployment.</div>
  <div class="rule"></div>
  <div class="grid">
    <div><strong>Stack</strong>Java 21, Spring Boot 3.5.16, Spring AI 1.1.8, PostgreSQL 16 + pgvector, Redis, React 19</div>
    <div><strong>Models (free)</strong>Gemini Flash, Groq, Ollama; ONNX MiniLM embeddings; MS MARCO cross-encoder</div>
    <div><strong>Quality</strong>50-question golden set, recall@5 0.84 (hybrid), CI regression gate</div>
    <div><strong>Engineering</strong>86 backend tests (Testcontainers + WireMock), 10 ADRs, Grafana dashboard</div>
  </div>
</div>
"""

MERMAID_FENCE = re.compile(r"```mermaid\n(.*?)```", re.S)


def assemble() -> str:
    """Concatenates the parts into one Markdown document."""
    parts = sorted(PARTS.glob("*.md"))
    if not parts:
        sys.exit(f"No parts found in {PARTS}")
    text = "\n\n".join(p.read_text(encoding="utf-8").strip() for p in parts) + "\n"
    MD_OUT.write_text(text, encoding="utf-8", newline="\n")
    print(f"Assembled {len(parts)} parts -> {MD_OUT} ({len(text):,} chars)")
    return text


def to_html(text: str) -> pathlib.Path:
    """Renders Markdown to a standalone HTML file with cover, TOC, highlighting and Mermaid."""
    diagrams = []

    def stash(match):
        diagrams.append(match.group(1))
        return f"\n\nMERMAIDPLACEHOLDER{len(diagrams) - 1}\n\n"

    body_md = MERMAID_FENCE.sub(stash, text)
    body_md = re.sub(r"^# .*\n", "", body_md, count=1)  # the cover replaces the H1 title
    md = markdown.Markdown(extensions=["tables", "fenced_code", "codehilite", "toc", "sane_lists"],
                           extension_configs={"toc": {"toc_depth": "2-3"}, "codehilite": {"guess_lang": False, "noclasses": True}})
    body = md.convert(body_md)
    for i, source in enumerate(diagrams):
        body = body.replace(f"<p>MERMAIDPLACEHOLDER{i}</p>", f'<pre class="mermaid">{html.escape(source)}</pre>')
    mermaid_js = mermaid_source()
    page = f"""<!doctype html>
<html lang="en"><head><meta charset="utf-8"><title>CodeMentor AI - Master Build Guide</title>
<style>{CSS}</style></head>
<body>
{COVER}
<div class="toc"><h2>Table of contents</h2>{md.toc}</div>
{body}
<script>{mermaid_js}</script>
<script>
  mermaid.initialize({{ startOnLoad: false, theme: "neutral", securityLevel: "loose", themeVariables: {{ fontSize: "15px" }}, flowchart: {{ htmlLabels: true, useMaxWidth: true }} }});
  mermaid.run({{ querySelector: "pre.mermaid" }}).then(() => {{ window.mermaidDone = true; }})
    .catch((e) => {{ window.mermaidError = String(e); window.mermaidDone = true; }});
</script>
</body></html>"""
    BUILD.mkdir(parents=True, exist_ok=True)
    HTML_OUT.write_text(page, encoding="utf-8")
    print(f"HTML -> {HTML_OUT} ({len(diagrams)} diagrams)")
    return HTML_OUT


def mermaid_source() -> str:
    """Returns Mermaid.js from scripts/node_modules or a cached download."""
    if MERMAID_LOCAL.exists():
        return MERMAID_LOCAL.read_text(encoding="utf-8")
    cached = BUILD / f"mermaid-{MERMAID_VERSION}.min.js"
    if not cached.exists():
        BUILD.mkdir(parents=True, exist_ok=True)
        print(f"Downloading {MERMAID_URL}")
        urllib.request.urlretrieve(MERMAID_URL, cached)
    return cached.read_text(encoding="utf-8")


def to_pdf(html_path: pathlib.Path) -> None:
    """Prints the HTML to PDF in headless Chrome once every diagram has rendered."""
    with sync_playwright() as p:
        try:
            browser = p.chromium.launch(channel="chrome")
        except Exception:
            browser = p.chromium.launch()
        page = browser.new_page()
        page.goto(html_path.as_uri(), wait_until="load")
        page.wait_for_function("window.mermaidDone === true", timeout=120_000)
        error = page.evaluate("window.mermaidError || null")
        if error:
            sys.exit(f"Mermaid rendering failed: {error}")
        page.pdf(path=str(PDF_OUT), format="A4", print_background=True,
                 margin={"top": "16mm", "bottom": "18mm", "left": "14mm", "right": "14mm"},
                 display_header_footer=True,
                 header_template="<span></span>",
                 footer_template='<div style="font-size:8px;width:100%;text-align:center;color:#64748b;">'
                                 'CodeMentor AI - Master Build Guide &middot; page <span class="pageNumber"></span> of '
                                 '<span class="totalPages"></span></div>')
        browser.close()
    print(f"PDF -> {PDF_OUT} ({PDF_OUT.stat().st_size / 1024:.0f} KB)")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--copy-to", type=pathlib.Path, default=DEFAULT_COPY_TO, help="extra folder to copy the PDF into")
    args = parser.parse_args()
    to_pdf(to_html(assemble()))
    if args.copy_to and args.copy_to.exists():
        target = args.copy_to / COPY_NAME
        shutil.copy2(PDF_OUT, target)
        print(f"Copied -> {target}")
    else:
        print(f"Copy skipped ({args.copy_to} does not exist)")
