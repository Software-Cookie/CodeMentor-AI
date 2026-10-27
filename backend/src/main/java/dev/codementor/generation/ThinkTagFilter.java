package dev.codementor.generation;

// Stateful filter for streamed tokens that hides <think>...</think> reasoning blocks emitted by some models.
// Tags can be split across chunks ("<thi" + "nk>"), so a small tail is buffered until it is unambiguous.
public final class ThinkTagFilter {

    private static final String OPEN = "<think>";
    private static final String CLOSE = "</think>";

    private final StringBuilder pending = new StringBuilder();
    private boolean inside;

    // Feeds the next streamed fragment and returns the text that is safe to show now.
    public String accept(String fragment) {
        pending.append(fragment);
        StringBuilder out = new StringBuilder();
        while (true) {
            String buf = pending.toString();
            if (inside) {
                int close = buf.indexOf(CLOSE);
                if (close < 0) {
                    keepTail(buf, CLOSE.length() - 1);
                    return out.toString();
                }
                pending.setLength(0);
                pending.append(buf.substring(close + CLOSE.length()));
                inside = false;
            } else {
                int open = buf.indexOf(OPEN);
                if (open < 0) {
                    int safe = safePrefixLength(buf);
                    out.append(buf, 0, safe);
                    pending.setLength(0);
                    pending.append(buf.substring(safe));
                    return out.toString();
                }
                out.append(buf, 0, open);
                pending.setLength(0);
                pending.append(buf.substring(open + OPEN.length()));
                inside = true;
            }
        }
    }

    // Returns whatever is still buffered at the end of the stream (outside a think block).
    public String flush() {
        String rest = inside ? "" : pending.toString();
        pending.setLength(0);
        return rest;
    }

    // Length of the prefix that cannot be the beginning of "<think>".
    private static int safePrefixLength(String buf) {
        int lt = buf.lastIndexOf('<');
        if (lt >= 0 && OPEN.startsWith(buf.substring(lt))) {
            return lt;
        }
        return buf.length();
    }

    // Inside a think block, only the last few chars could start "</think>"; drop the rest.
    private void keepTail(String buf, int n) {
        String tail = buf.length() > n ? buf.substring(buf.length() - n) : buf;
        pending.setLength(0);
        pending.append(tail);
    }
}
