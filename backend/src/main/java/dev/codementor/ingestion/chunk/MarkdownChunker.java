package dev.codementor.ingestion.chunk;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Heading-aware recursive splitter for Markdown and plain text (also used for text extracted from PDF/DOCX).
// Algorithm:
//   1. Split the document into sections at ATX headings (# .. ######), ignoring '#' inside fenced code blocks,
//      and remember each section's heading path ("Guide > Install > Docker").
//   2. Recursively split any section that is too large: section -> paragraphs -> line windows.
//   3. Greedily pack the resulting units into chunks of roughly docTarget tokens (between min and max),
//      preferring to cut at heading boundaries.
//   4. Add ~10-15% overlap by repeating the tail of the previous chunk when the two are contiguous.
// Every chunk is a contiguous line range, so citations point at exact lines of the original document.
public class MarkdownChunker {

    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*#*\\s*$");

    private final int targetTokens;
    private final int minTokens;
    private final int maxTokens;
    private final double overlap;

    // A unit is a contiguous line range that is never split further during packing.
    record Unit(int start, int end, int tokens, String headingPath, int level, boolean sectionStart) {
    }

    // Token budgets (target/min/max) and the overlap ratio.
    public MarkdownChunker(int targetTokens, int minTokens, int maxTokens, double overlap) {
        if (!(minTokens <= targetTokens && targetTokens <= maxTokens)) {
            throw new IllegalArgumentException("Require min <= target <= max");
        }
        this.targetTokens = targetTokens;
        this.minTokens = minTokens;
        this.maxTokens = maxTokens;
        this.overlap = overlap;
    }

    // Splits a document into SECTION chunks.
    public List<Chunk> chunk(String path, String language, String text) {
        String[] lines = SourceLines.split(text);
        List<Unit> units = new ArrayList<>();
        for (Unit section : sections(lines)) {
            splitRecursively(lines, section, units);
        }
        List<int[]> packed = pack(units);
        List<Chunk> chunks = new ArrayList<>();
        int[] previous = null;
        for (int[] range : packed) {
            int start = range[0];
            int end = range[1];
            String headingPath = headingAt(units, start);
            if (previous != null && previous[1] + 1 == start) {
                start = overlapStart(lines, previous[0], previous[1], range);
            }
            previous = range;
            if (SourceLines.isBlank(lines, start, end)) {
                continue;
            }
            String header = "// File: " + path + (headingPath.isEmpty() ? "" : "\n// Section: " + headingPath);
            chunks.add(new Chunk(path, language, ChunkKind.SECTION,
                    headingPath.isEmpty() ? path : headingPath, start, end, header, SourceLines.slice(lines, start, end)));
        }
        return chunks;
    }

    // Step 1: one unit per heading-delimited section (1-based inclusive line ranges).
    List<Unit> sections(String[] lines) {
        List<Unit> sections = new ArrayList<>();
        Deque<String[]> stack = new ArrayDeque<>(); // [level, title]
        boolean inFence = false;
        int sectionStart = 1;
        String currentPath = "";
        int currentLevel = 0;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.stripLeading();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence;
                continue;
            }
            if (inFence) {
                continue;
            }
            Matcher m = HEADING.matcher(line);
            if (m.matches()) {
                int lineNo = i + 1;
                if (lineNo > sectionStart) {
                    sections.add(unit(lines, sectionStart, lineNo - 1, currentPath, currentLevel, true));
                }
                int level = m.group(1).length();
                while (!stack.isEmpty() && Integer.parseInt(stack.peek()[0]) >= level) {
                    stack.pop();
                }
                stack.push(new String[] {String.valueOf(level), m.group(2).strip()});
                currentPath = breadcrumb(stack);
                currentLevel = level;
                sectionStart = lineNo;
            }
        }
        if (sectionStart <= lines.length) {
            sections.add(unit(lines, sectionStart, lines.length, currentPath, currentLevel, true));
        }
        return sections;
    }

    // Step 2: keep small sections whole; split large ones into paragraphs, then into line windows.
    private void splitRecursively(String[] lines, Unit section, List<Unit> out) {
        if (section.tokens() <= maxTokens) {
            out.add(section);
            return;
        }
        boolean first = true;
        for (int[] para : paragraphs(lines, section.start(), section.end())) {
            Unit p = unit(lines, para[0], para[1], section.headingPath(), section.level(), first);
            first = false;
            if (p.tokens() <= maxTokens) {
                out.add(p);
            } else {
                for (int[] w : LineWindowChunker.windows(lines, p.start() - 1, p.end(), maxTokens, 0)) {
                    out.add(unit(lines, w[0], w[1], section.headingPath(), section.level(), false));
                }
            }
        }
    }

    // Paragraph ranges inside [start,end]: blank lines separate paragraphs, except inside fenced code.
    private static List<int[]> paragraphs(String[] lines, int start, int end) {
        List<int[]> result = new ArrayList<>();
        boolean inFence = false;
        int paraStart = start;
        for (int ln = start; ln <= end; ln++) {
            String trimmed = lines[ln - 1].strip();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence;
            }
            if (!inFence && trimmed.isEmpty() && ln > paraStart) {
                result.add(new int[] {paraStart, ln});
                paraStart = ln + 1;
            }
        }
        if (paraStart <= end) {
            result.add(new int[] {paraStart, end});
        }
        return result;
    }

    // Step 3: greedy packing. Cut when adding the next unit would exceed max, when a top-level (#/##) section
    // starts and we already have >= min tokens, or when any section starts and we reached the target.
    List<int[]> pack(List<Unit> units) {
        List<int[]> result = new ArrayList<>();
        int start = -1;
        int end = -1;
        int tokens = 0;
        for (Unit u : units) {
            boolean cut = start >= 0 && (tokens + u.tokens() > maxTokens
                    || (u.sectionStart() && u.level() > 0 && u.level() <= 2 && tokens >= minTokens)
                    || (u.sectionStart() && tokens >= targetTokens));
            if (cut) {
                result.add(new int[] {start, end});
                start = -1;
                tokens = 0;
            }
            if (start < 0) {
                start = u.start();
            }
            end = u.end();
            tokens += u.tokens();
        }
        if (start >= 0) {
            result.add(new int[] {start, end});
        }
        return result;
    }

    // Step 4: move the chunk start back so it repeats ~overlap of the previous chunk's tokens.
    private int overlapStart(String[] lines, int prevStart, int prevEnd, int[] range) {
        int prevTokens = SourceLines.tokens(lines, prevStart - 1, prevEnd);
        int budget = (int) Math.round(prevTokens * overlap);
        int start = range[0];
        int used = 0;
        while (start - 1 >= prevStart && used + TokenEstimator.estimateLine(lines[start - 2]) <= budget) {
            used += TokenEstimator.estimateLine(lines[start - 2]);
            start--;
        }
        return start;
    }

    // Heading path of the unit that contains a given line.
    private static String headingAt(List<Unit> units, int line) {
        for (Unit u : units) {
            if (line >= u.start() && line <= u.end()) {
                return u.headingPath();
            }
        }
        return "";
    }

    // Creates a unit and computes its token estimate.
    private static Unit unit(String[] lines, int start, int end, String path, int level, boolean sectionStart) {
        return new Unit(start, end, SourceLines.tokens(lines, start - 1, end), path, level, sectionStart);
    }

    // "H1 > H2 > H3" from the heading stack (stack top = deepest heading).
    private static String breadcrumb(Deque<String[]> stack) {
        List<String> titles = new ArrayList<>();
        stack.descendingIterator().forEachRemaining(h -> titles.add(h[1]));
        return String.join(" > ", titles);
    }
}
