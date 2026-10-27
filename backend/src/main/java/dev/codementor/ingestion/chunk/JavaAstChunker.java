package dev.codementor.ingestion.chunk;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.AnnotationDeclaration;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.nodeTypes.NodeWithImplements;
import com.github.javaparser.ast.stmt.BlockStmt;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

// AST-aware chunker for Java using JavaParser.
// Output per type:
//   * one METHOD chunk per method / constructor / initializer, including its Javadoc and annotations;
//     methods larger than the token budget are split into overlapping windows ("part i/n");
//   * one TYPE "skeleton" chunk: declaration, fields and member signatures with bodies elided
//     (answers questions like "what fields does Owner have?" that no single method answers).
// Every chunk gets a context header (file, package, imports summary, enclosing type signature) because a
// method body alone rarely says which class or framework it belongs to.
// If the file does not parse (syntax error, preview features) we fall back to line windows rather than lose it.
public class JavaAstChunker {

    private static final int MAX_IMPORTS_IN_HEADER = 12;

    private final int maxTokens;
    private final double overlap;
    private final LineWindowChunker fallback;

    // maxTokens = budget per chunk; overlap = fraction repeated when a large method is split.
    public JavaAstChunker(int maxTokens, double overlap) {
        this.maxTokens = maxTokens;
        this.overlap = overlap;
        this.fallback = new LineWindowChunker(maxTokens, overlap);
    }

    // Parses the file and produces METHOD + TYPE chunks, or WINDOW chunks if parsing fails.
    public List<Chunk> chunk(String path, String source) {
        String normalized = SourceLines.normalize(source);
        String[] lines = SourceLines.split(normalized);
        // A new parser per call: JavaParser instances are not thread-safe and are cheap to create.
        JavaParser parser = new JavaParser(new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setAttributeComments(true));
        ParseResult<CompilationUnit> result = parser.parse(normalized);
        if (!result.isSuccessful() || result.getResult().isEmpty()) {
            return fallback.chunk(path, "java", normalized);
        }
        CompilationUnit cu = result.getResult().get();
        String pkg = cu.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("(default)");
        String imports = summarizeImports(cu.getImports());

        List<Chunk> chunks = new ArrayList<>();
        for (TypeDeclaration<?> type : cu.getTypes()) {
            visitType(type, type.getNameAsString(), path, pkg, imports, lines, chunks);
        }
        return chunks.isEmpty() ? fallback.chunk(path, "java", normalized) : chunks;
    }

    // Emits chunks for one type and recurses into its member (nested) types.
    private void visitType(TypeDeclaration<?> type, String qualifiedName, String path, String pkg,
                           String imports, String[] lines, List<Chunk> out) {
        String signature = typeSignature(type);
        String header = "// File: " + path + "\n// Package: " + pkg + "\n// Imports: " + imports
                + "\n// In: " + signature;

        out.addAll(skeletonChunks(type, qualifiedName, path, header, lines));

        for (BodyDeclaration<?> member : type.getMembers()) {
            if (member instanceof TypeDeclaration<?> nested) {
                visitType(nested, qualifiedName + "." + nested.getNameAsString(), path, pkg, imports, lines, out);
            } else if (member instanceof CallableDeclaration<?> callable) {
                out.addAll(memberChunks(member, qualifiedName + "#" + callableSignature(callable), path, header, lines));
            } else if (member instanceof CompactConstructorDeclaration compact) {
                out.addAll(memberChunks(member, qualifiedName + "#" + compact.getNameAsString() + "(compact)", path, header, lines));
            } else if (member instanceof InitializerDeclaration init) {
                out.addAll(memberChunks(member, qualifiedName + "#" + (init.isStatic() ? "static{}" : "{}"), path, header, lines));
            }
        }
    }

    // Builds the METHOD chunk(s) for a callable member, including its leading comment; splits large members.
    private List<Chunk> memberChunks(BodyDeclaration<?> member, String symbol, String path, String header, String[] lines) {
        int begin = beginLine(member);
        int end = member.getEnd().map(p -> p.line).orElse(begin);
        List<Chunk> chunks = new ArrayList<>();
        if (SourceLines.tokens(lines, begin - 1, end) <= maxTokens) {
            chunks.add(new Chunk(path, "java", ChunkKind.METHOD, symbol, begin, end, header,
                    SourceLines.slice(lines, begin, end)));
            return chunks;
        }
        List<int[]> windows = LineWindowChunker.windows(lines, begin - 1, end, maxTokens, overlap);
        for (int i = 0; i < windows.size(); i++) {
            int[] w = windows.get(i);
            String partSymbol = symbol + " [part " + (i + 1) + "/" + windows.size() + "]";
            chunks.add(new Chunk(path, "java", ChunkKind.METHOD, partSymbol, w[0], w[1], header,
                    SourceLines.slice(lines, w[0], w[1])));
        }
        return chunks;
    }

    // Builds the TYPE skeleton: every line of the type except member comments and the interiors of method bodies
    // and nested types, which are replaced by an "omitted" marker. Lines keep their real numbers ("NN| code") so citations stay exact.
    private List<Chunk> skeletonChunks(TypeDeclaration<?> type, String qualifiedName, String path,
                                       String header, String[] lines) {
        int begin = beginLine(type);
        int end = type.getEnd().map(p -> p.line).orElse(begin);
        boolean[] elided = new boolean[lines.length + 2];
        for (BodyDeclaration<?> member : type.getMembers()) {
            // Member comments (often long Javadoc) are elided too: the METHOD chunks already carry them.
            member.getComment().ifPresent(comment -> {
                int cBegin = comment.getBegin().map(p -> p.line).orElse(0);
                int cEnd = comment.getEnd().map(p -> p.line).orElse(-1);
                for (int ln = Math.max(1, cBegin); ln <= cEnd && ln < elided.length; ln++) {
                    elided[ln] = true;
                }
            });
            Optional<? extends Node> body = bodyOf(member);
            if (body.isPresent()) {
                int bBegin = body.get().getBegin().map(p -> p.line).orElse(0);
                int bEnd = body.get().getEnd().map(p -> p.line).orElse(0);
                for (int ln = bBegin + 1; ln < bEnd; ln++) {
                    elided[ln] = true;
                }
            }
        }

        List<String> rendered = new ArrayList<>();
        List<Integer> numbers = new ArrayList<>();
        int runStart = -1;
        for (int ln = begin; ln <= Math.min(end, lines.length); ln++) {
            if (elided[ln]) {
                if (runStart < 0) {
                    runStart = ln;
                }
                continue;
            }
            if (runStart >= 0) {
                rendered.add("    ...| (lines " + runStart + "-" + (ln - 1) + " omitted)");
                numbers.add(ln - 1);
                runStart = -1;
            }
            rendered.add(ln + "| " + lines[ln - 1]);
            numbers.add(ln);
        }

        List<Chunk> chunks = new ArrayList<>();
        int i = 0;
        int part = 0;
        List<Chunk> parts = new ArrayList<>();
        while (i < rendered.size()) {
            int tokens = 0;
            int j = i;
            while (j < rendered.size() && (j == i || tokens + TokenEstimator.estimateLine(rendered.get(j)) <= maxTokens)) {
                tokens += TokenEstimator.estimateLine(rendered.get(j));
                j++;
            }
            part++;
            parts.add(new Chunk(path, "java", ChunkKind.TYPE, qualifiedName, numbers.get(i), numbers.get(j - 1),
                    header, String.join("\n", rendered.subList(i, j))));
            i = j;
        }
        if (parts.size() == 1) {
            chunks.add(parts.get(0));
        } else {
            for (int p = 0; p < parts.size(); p++) {
                Chunk c = parts.get(p);
                chunks.add(new Chunk(c.path(), c.language(), c.kind(),
                        c.symbol() + " [skeleton " + (p + 1) + "/" + part + "]",
                        c.startLine(), c.endLine(), c.header(), c.content()));
            }
        }
        return chunks;
    }

    // The block whose interior is elided in a skeleton (method/constructor/initializer body or nested type).
    private static Optional<? extends Node> bodyOf(BodyDeclaration<?> member) {
        if (member instanceof MethodDeclaration m) {
            return m.getBody();
        }
        if (member instanceof ConstructorDeclaration c) {
            return Optional.of(c.getBody());
        }
        if (member instanceof CompactConstructorDeclaration cc) {
            return Optional.of(cc.getBody());
        }
        if (member instanceof InitializerDeclaration init) {
            BlockStmt b = init.getBody();
            return Optional.of(b);
        }
        if (member instanceof TypeDeclaration<?> nested) {
            return Optional.of(nested);
        }
        return Optional.empty();
    }

    // First line of a node including its attached Javadoc/comment (annotations are already inside the node range).
    private static int beginLine(Node node) {
        int begin = node.getBegin().map(p -> p.line).orElse(1);
        if (node.getComment().isPresent()) {
            begin = Math.min(begin, node.getComment().get().getBegin().map(p -> p.line).orElse(begin));
        }
        return begin;
    }

    // "name(Type1,Type2)" so overloads get distinct symbols.
    private static String callableSignature(CallableDeclaration<?> c) {
        String params = c.getParameters().stream()
                .map(p -> p.getType().asString() + (p.isVarArgs() ? "..." : ""))
                .collect(Collectors.joining(","));
        return c.getNameAsString() + "(" + params + ")";
    }

    // Compact declaration such as "@Controller public class OwnerController extends Base implements Api".
    static String typeSignature(TypeDeclaration<?> type) {
        StringBuilder sb = new StringBuilder();
        type.getAnnotations().forEach(a -> sb.append('@').append(a.getNameAsString()).append(' '));
        type.getModifiers().forEach(m -> sb.append(m.getKeyword().asString()).append(' '));
        if (type instanceof ClassOrInterfaceDeclaration c) {
            sb.append(c.isInterface() ? "interface " : "class ").append(c.getNameAsString());
            if (!c.getTypeParameters().isEmpty()) {
                sb.append(c.getTypeParameters().stream().map(Node::toString).collect(Collectors.joining(", ", "<", ">")));
            }
            if (!c.getExtendedTypes().isEmpty()) {
                sb.append(" extends ").append(c.getExtendedTypes().stream().map(Node::toString).collect(Collectors.joining(", ")));
            }
        } else if (type instanceof RecordDeclaration r) {
            sb.append("record ").append(r.getNameAsString())
                    .append(r.getParameters().stream().map(Node::toString).collect(Collectors.joining(", ", "(", ")")));
        } else if (type instanceof EnumDeclaration e) {
            sb.append("enum ").append(e.getNameAsString());
        } else if (type instanceof AnnotationDeclaration a) {
            sb.append("@interface ").append(a.getNameAsString());
        } else {
            sb.append(type.getNameAsString());
        }
        if (type instanceof NodeWithImplements<?> impl && !impl.getImplementedTypes().isEmpty()) {
            sb.append(" implements ").append(impl.getImplementedTypes().stream().map(Node::toString).collect(Collectors.joining(", ")));
        }
        return sb.toString().strip();
    }

    // Short imports list for the header: up to 12 names, then "(+N more)".
    static String summarizeImports(List<ImportDeclaration> imports) {
        if (imports.isEmpty()) {
            return "(none)";
        }
        List<String> names = imports.stream()
                .map(i -> (i.isStatic() ? "static " : "") + i.getNameAsString() + (i.isAsterisk() ? ".*" : ""))
                .toList();
        String shown = String.join(", ", names.subList(0, Math.min(MAX_IMPORTS_IN_HEADER, names.size())));
        int more = names.size() - MAX_IMPORTS_IN_HEADER;
        return more > 0 ? shown + " (+" + more + " more)" : shown;
    }
}
