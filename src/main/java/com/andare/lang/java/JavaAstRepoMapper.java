package com.andare.lang.java;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.DiagnosticListener;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Deterministic, zero-LLM-token Java 21 AST repository map generator and BM25
 * context slicer built on the JDK's {@link JavacTask}, {@link TreeScanner}, and
 * {@link SourcePositions}.
 */
public final class JavaAstRepoMapper {

    private static final Set<String> IGNORED_DIRS = Set.of(
            ".git", "target", "build", ".gradle", "node_modules", ".idea", ".vscode", ".andare");
    private static final Set<String> BOILERPLATE_METHODS = Set.of("toString", "hashCode", "equals");
    private static final Set<String> STOP_WORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "by", "can", "do", "for", "from",
            "have", "how", "i", "if", "in", "into", "is", "it", "its", "let", "lets", "make",
            "me", "my", "new", "of", "on", "one", "or", "our", "out", "please", "should",
            "so", "some", "that", "the", "their", "then", "there", "this", "to", "up", "use",
            "want", "we", "when", "where", "which", "with", "would", "you", "add", "create",
            "update", "modify", "change", "implement", "feature", "functionality", "java",
            "file", "class", "method", "code", "ecco", "andare");
    private static final int MAX_FILES = 400;

    private final Map<Path, CachedFileAst> astCache = new ConcurrentHashMap<>();

    public record MemberSpan(
            String kind,
            String name,
            String signature,
            int startOffset,
            int endOffset,
            int startLine,
            int endLine) {}

    public record TypeOutline(
            String kind,
            String name,
            String headerClause,
            List<String> annotations,
            List<String> fieldDeclarations,
            List<String> signatures,
            List<MemberSpan> memberSpans,
            int startOffset,
            int endOffset,
            int startLine,
            int endLine) {}

    public record FileOutline(
            Path file,
            String relativePath,
            String packageName,
            int packageEndOffset,
            int lastImportEndOffset,
            List<String> imports,
            boolean isTest,
            List<TypeOutline> types,
            Set<String> rawReferencedIdentifiers,
            Set<String> rawMemberCalls) {}

    public record ParseCheckResult(
            FileOutline outline,
            List<String> syntaxErrors) {
        public boolean hasErrors() {
            return syntaxErrors != null && !syntaxErrors.isEmpty();
        }
    }

    private record CachedFileAst(FileTime lastModified, FileOutline outline) {}

    public record RankedFile(
            FileOutline outline,
            Set<String> internalCalls,
            int inboundCount,
            double centralityScore) {}

    /**
     * Parses a single in-memory Java source string using {@link JavacTask}, returning
     * exact {@link SourcePositions} spans plus any syntax diagnostics.
     */
    public static ParseCheckResult parseSingleSource(Path root, Path file, String sourceContent) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IOException("JDK JavaCompiler is unavailable (requires JDK 21+).");
        }
        Path normFile = file.toAbsolutePath().normalize();
        String rel = root != null && normFile.startsWith(root.toAbsolutePath().normalize())
                ? root.toAbsolutePath().normalize().relativize(normFile).toString().replace('\\', '/')
                : normFile.getFileName().toString();

        InMemoryJavaFile obj = new InMemoryJavaFile(normFile, sourceContent);
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        JavacTask task = (JavacTask) compiler.getTask(
                null, null, diagnostics, List.of("--release", "21", "-proc:none"), null, List.of(obj));

        Iterable<? extends CompilationUnitTree> units = task.parse();
        SourcePositions positions = Trees.instance(task).getSourcePositions();

        FileOutline outline = null;
        for (CompilationUnitTree unit : units) {
            outline = extractFileOutline(normFile, rel, unit, positions);
        }

        List<String> errors = new ArrayList<>();
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
            if (d.getKind() == Diagnostic.Kind.ERROR) {
                errors.add("L" + d.getLineNumber() + ":" + d.getColumnNumber() + " " + d.getMessage(Locale.ROOT));
            }
        }
        return new ParseCheckResult(outline, errors);
    }

    public String buildDenseMap(Path projectRoot, int maxChars) throws IOException {
        List<RankedFile> ranked = analyzeAndRank(projectRoot);
        if (ranked.isEmpty()) {
            return "No Java source files found under " + projectRoot;
        }
        StringBuilder sb = new StringBuilder();
        for (RankedFile rf : ranked) {
            if (rf.outline().isTest()) {
                continue;
            }
            String block = formatFileBlock(rf);
            if (maxChars > 0 && sb.length() + block.length() > maxChars) {
                sb.append("... (map truncated at ").append(maxChars)
                        .append(" chars; hub classes shown first)\n");
                break;
            }
            sb.append(block);
        }
        return sb.toString().trim();
    }

    /**
     * Stage 1 BM25 Context Slicing: scores indexed classes against {@code query}
     * via Okapi BM25 + hub centrality and returns only the top {@code topK} most
     * relevant class signatures (~300–450 tokens) so a 1.7B model stays razor-focused.
     */
    public String buildBm25Slice(Path projectRoot, String query, int topK, int maxChars) throws IOException {
        List<RankedFile> selected = selectTopRelevantFiles(projectRoot, query, topK);
        if (selected.isEmpty()) {
            return "No Java source files found under " + projectRoot;
        }
        return formatCompactSlice(selected, maxChars, 600);
    }

    /**
     * Formats a BM25-ranked list of files within {@code maxChars}, giving the #1 ranked
     * file extra room ({@code 2x maxPerFileChars}) so hub classes like {@code ChatCli}
     * keep their key method signatures visible instead of truncating at constructors.
     */
    public static String formatCompactSlice(List<RankedFile> files, int maxChars, int maxPerFileChars) {
        StringBuilder sb = new StringBuilder();
        int basePerFileCap = Math.max(250, maxPerFileChars);
        for (int i = 0; i < files.size(); i++) {
            RankedFile rf = files.get(i);
            int perFileCap = (i == 0) ? Math.max(basePerFileCap, basePerFileCap * 2) : basePerFileCap;
            String block = formatFileBlock(rf);
            if (block.length() > perFileCap) {
                block = truncateBlockOnLineBoundary(block, perFileCap);
            }
            if (maxChars > 0 && sb.length() + block.length() > maxChars) {
                int remaining = maxChars - sb.length();
                if (remaining >= 220) {
                    sb.append(truncateBlockOnLineBoundary(block, remaining));
                }
                break;
            }
            sb.append(block);
        }
        return sb.toString().trim();
    }

    private static String truncateBlockOnLineBoundary(String block, int limit) {
        if (block.length() <= limit) {
            return block;
        }
        int cut = block.lastIndexOf('\n', Math.max(0, limit - 28));
        if (cut <= 0) {
            cut = Math.max(1, limit - 28);
        }
        return block.substring(0, cut) + "\n    ... (more members)\n";
    }

    public List<RankedFile> selectTopRelevantFiles(Path projectRoot, String query, int topK) throws IOException {
        List<RankedFile> allRanked = analyzeAndRank(projectRoot);
        List<RankedFile> candidates = new ArrayList<>();
        Map<String, RankedFile> byTypeName = new LinkedHashMap<>();
        for (RankedFile rf : allRanked) {
            if (!rf.outline().isTest()) {
                candidates.add(rf);
                for (TypeOutline t : rf.outline().types()) {
                    byTypeName.putIfAbsent(t.name(), rf);
                }
            }
        }
        if (candidates.isEmpty()) {
            return List.of();
        }
        int limit = Math.max(1, topK);
        List<String> queryTerms = tokenizeForBm25(query);
        if (queryTerms.isEmpty()) {
            return candidates.subList(0, Math.min(limit, candidates.size()));
        }

        // Build term-frequency bags and document frequencies
        int nDocs = candidates.size();
        List<Map<String, Integer>> docTermFreqs = new ArrayList<>(nDocs);
        int[] docLengths = new int[nDocs];
        Map<String, Integer> docFreq = new HashMap<>();
        double totalLen = 0.0;

        for (int i = 0; i < nDocs; i++) {
            Map<String, Integer> tf = buildDocumentTermWeights(candidates.get(i));
            docTermFreqs.add(tf);
            int len = 0;
            for (int w : tf.values()) {
                len += w;
            }
            docLengths[i] = Math.max(1, len);
            totalLen += docLengths[i];
            for (String term : tf.keySet()) {
                docFreq.merge(term, 1, Integer::sum);
            }
        }
        double avgDl = Math.max(1.0, totalLen / nDocs);
        double k1 = 1.5;
        double b = 0.75;

        record Scored(RankedFile file, double score) {}
        List<Scored> scored = new ArrayList<>(nDocs);
        for (int i = 0; i < nDocs; i++) {
            RankedFile rf = candidates.get(i);
            Map<String, Integer> tf = docTermFreqs.get(i);
            double bm25 = 0.0;
            for (String qTerm : queryTerms) {
                int freq = tf.getOrDefault(qTerm, 0);
                if (freq == 0) {
                    // Prefix match fallback (e.g. "clear" matching "clearContext" / "clearing")
                    for (Map.Entry<String, Integer> e : tf.entrySet()) {
                        if (qTerm.length() >= 4
                                && (e.getKey().startsWith(qTerm) || qTerm.startsWith(e.getKey()))) {
                            freq += Math.max(1, e.getValue() / 2);
                        }
                    }
                }
                if (freq <= 0) {
                    continue;
                }
                int df = docFreq.getOrDefault(qTerm, 1);
                double idf = Math.log(1.0 + (nDocs - df + 0.5) / (df + 0.5));
                double norm = freq * (k1 + 1.0) / (freq + k1 * (1.0 - b + b * (docLengths[i] / avgDl)));
                bm25 += idf * norm;
            }
            double hubPrior = 0.25 * Math.log1p(rf.inboundCount()) + 2.0 * rf.centralityScore();
            double combined = bm25 > 0 ? (bm25 + hubPrior) : (0.05 * hubPrior);
            scored.add(new Scored(rf, combined));
        }

        scored.sort(Comparator.comparingDouble(Scored::score).reversed());

        List<RankedFile> selected = new ArrayList<>();
        Set<String> seenPaths = new LinkedHashSet<>();
        int primaryPick = Math.min(Math.max(4, limit - 2), scored.size());
        for (int i = 0; i < primaryPick && selected.size() < limit; i++) {
            RankedFile rf = scored.get(i).file();
            if (seenPaths.add(rf.outline().relativePath())) {
                selected.add(rf);
            }
        }

        // 1-hop interface/collaborator expansion for top hits so key contracts (like Tool) are always present
        List<RankedFile> snapshot = List.copyOf(selected);
        for (RankedFile rf : snapshot) {
            if (selected.size() >= limit) {
                break;
            }
            for (String call : rf.internalCalls()) {
                int dot = call.indexOf('.');
                String targetType = dot > 0 ? call.substring(0, dot) : call;
                RankedFile dep = byTypeName.get(targetType);
                if (dep != null && seenPaths.add(dep.outline().relativePath())) {
                    selected.add(dep);
                    if (selected.size() >= limit) {
                        break;
                    }
                }
            }
        }

        // Fill remaining slots up to limit from scored list
        for (Scored s : scored) {
            if (selected.size() >= limit) {
                break;
            }
            if (seenPaths.add(s.file().outline().relativePath())) {
                selected.add(s.file());
            }
        }
        return selected;
    }

    private static Map<String, Integer> buildDocumentTermWeights(RankedFile rf) {
        Map<String, Integer> weights = new HashMap<>();
        FileOutline fo = rf.outline();
        addTerms(weights, fo.relativePath(), 2);
        for (TypeOutline t : fo.types()) {
            addTerms(weights, t.name(), 4);
            addTerms(weights, t.headerClause(), 3);
            for (String f : t.fieldDeclarations()) {
                addTerms(weights, f, 2);
            }
            for (String sig : t.signatures()) {
                addTerms(weights, sig, 2);
            }
        }
        for (String call : rf.internalCalls()) {
            addTerms(weights, call, 1);
        }
        return weights;
    }

    private static void addTerms(Map<String, Integer> dest, String text, int weight) {
        for (String tok : tokenizeForBm25(text)) {
            dest.merge(tok, weight, Integer::sum);
        }
    }

    static List<String> tokenizeForBm25(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        // Split camelCase / PascalCase boundaries before tokenizing non-alphanumeric separators
        String expanded = text.replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                .replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2");
        String[] parts = expanded.toLowerCase(Locale.ROOT).split("[^a-z0-9]+");
        List<String> out = new ArrayList<>();
        for (String p : parts) {
            if (p.length() >= 2 && !STOP_WORDS.contains(p)) {
                out.add(p);
            }
        }
        return out;
    }

    public List<RankedFile> analyzeAndRank(Path projectRoot) throws IOException {
        Path normRoot = projectRoot.toAbsolutePath().normalize();
        List<Path> javaFiles = collectJavaFiles(normRoot);
        Set<Path> activeSet = Set.copyOf(javaFiles);
        astCache.keySet().removeIf(p -> !activeSet.contains(p));

        List<FileOutline> outlines = new ArrayList<>(javaFiles.size());
        List<Path> toParse = new ArrayList<>();
        Map<Path, FileTime> mtimes = new HashMap<>();

        for (Path file : javaFiles) {
            FileTime mtime = Files.getLastModifiedTime(file);
            mtimes.put(file, mtime);
            CachedFileAst cached = astCache.get(file);
            if (cached != null && cached.lastModified().equals(mtime)) {
                outlines.add(cached.outline());
            } else {
                toParse.add(file);
            }
        }

        if (!toParse.isEmpty()) {
            List<FileOutline> newlyParsed = parseBatch(normRoot, toParse);
            for (FileOutline fo : newlyParsed) {
                FileTime mt = mtimes.get(fo.file());
                if (mt != null) {
                    astCache.put(fo.file(), new CachedFileAst(mt, fo));
                }
                outlines.add(fo);
            }
        }

        Map<String, String> typeNameToRelPath = new LinkedHashMap<>();
        for (FileOutline fo : outlines) {
            if (fo.isTest()) {
                continue;
            }
            for (TypeOutline t : fo.types()) {
                typeNameToRelPath.putIfAbsent(t.name(), fo.relativePath());
            }
        }

        Map<String, Set<String>> outboundDisplayCalls = new LinkedHashMap<>();
        Map<String, Set<String>> outboundFileDeps = new LinkedHashMap<>();
        Map<String, Integer> inboundCounts = new HashMap<>();

        for (FileOutline fo : outlines) {
            Set<String> ownTypes = new LinkedHashSet<>();
            for (TypeOutline t : fo.types()) {
                ownTypes.add(t.name());
            }

            Set<String> displayCalls = new LinkedHashSet<>();
            Set<String> depFiles = new LinkedHashSet<>();

            for (String call : fo.rawMemberCalls()) {
                int dot = call.indexOf('.');
                String targetType = dot > 0 ? call.substring(0, dot) : call;
                String targetFile = typeNameToRelPath.get(targetType);
                if (targetFile != null && !ownTypes.contains(targetType)) {
                    displayCalls.add(call);
                    depFiles.add(targetFile);
                }
            }
            for (String ident : fo.rawReferencedIdentifiers()) {
                String targetFile = typeNameToRelPath.get(ident);
                if (targetFile != null && !ownTypes.contains(ident)) {
                    boolean alreadyCovered = displayCalls.stream().anyMatch(c -> c.startsWith(ident + "."));
                    if (!alreadyCovered) {
                        displayCalls.add(ident);
                    }
                    depFiles.add(targetFile);
                }
            }

            outboundDisplayCalls.put(fo.relativePath(), displayCalls);
            outboundFileDeps.put(fo.relativePath(), depFiles);
            for (String dep : depFiles) {
                inboundCounts.merge(dep, 1, Integer::sum);
            }
        }

        Map<String, Double> scores = computePageRank(outlines, outboundFileDeps);

        List<RankedFile> ranked = new ArrayList<>(outlines.size());
        for (FileOutline fo : outlines) {
            String rel = fo.relativePath();
            ranked.add(new RankedFile(
                    fo,
                    outboundDisplayCalls.getOrDefault(rel, Set.of()),
                    inboundCounts.getOrDefault(rel, 0),
                    scores.getOrDefault(rel, 0.0)));
        }

        ranked.sort(Comparator
                .comparing((RankedFile rf) -> rf.outline().isTest())
                .thenComparing(Comparator.comparingDouble(RankedFile::centralityScore).reversed())
                .thenComparing(Comparator.comparingInt(RankedFile::inboundCount).reversed())
                .thenComparing(rf -> rf.outline().relativePath()));
        return ranked;
    }

    private static Map<String, Double> computePageRank(
            List<FileOutline> outlines,
            Map<String, Set<String>> outboundDeps) {
        List<String> nodes = new ArrayList<>();
        for (FileOutline fo : outlines) {
            if (!fo.isTest()) {
                nodes.add(fo.relativePath());
            }
        }
        int n = nodes.size();
        Map<String, Double> rank = new HashMap<>();
        if (n == 0) {
            return rank;
        }
        double init = 1.0 / n;
        for (String node : nodes) {
            rank.put(node, init);
        }
        double damping = 0.85;
        for (int iter = 0; iter < 4; iter++) {
            Map<String, Double> next = new HashMap<>();
            for (String node : nodes) {
                next.put(node, (1.0 - damping) / n);
            }
            for (String src : nodes) {
                Set<String> deps = outboundDeps.getOrDefault(src, Set.of());
                if (deps.isEmpty()) {
                    continue;
                }
                double share = damping * rank.get(src) / deps.size();
                for (String dst : deps) {
                    if (next.containsKey(dst)) {
                        next.merge(dst, share, Double::sum);
                    }
                }
            }
            rank = next;
        }
        return rank;
    }

    private List<FileOutline> parseBatch(Path root, List<Path> files) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IOException("JDK JavaCompiler is unavailable (requires a JDK 21+ runtime).");
        }

        List<InMemoryJavaFile> sources = new ArrayList<>(files.size());
        Map<URI, Path> uriToPath = new HashMap<>();
        for (Path f : files) {
            String content = Files.readString(f, StandardCharsets.UTF_8);
            InMemoryJavaFile obj = new InMemoryJavaFile(f, content);
            sources.add(obj);
            uriToPath.put(obj.toUri(), f);
        }

        DiagnosticListener<JavaFileObject> silent = diagnostic -> {};
        JavacTask task = (JavacTask) compiler.getTask(
                null, null, silent, List.of("--release", "21", "-proc:none"), null, sources);

        Iterable<? extends CompilationUnitTree> units = task.parse();
        SourcePositions positions = Trees.instance(task).getSourcePositions();

        List<FileOutline> results = new ArrayList<>(files.size());
        for (CompilationUnitTree unit : units) {
            Path file = uriToPath.get(unit.getSourceFile().toUri());
            if (file == null) {
                continue;
            }
            String rel = root.relativize(file).toString().replace('\\', '/');
            results.add(extractFileOutline(file, rel, unit, positions));
        }
        return results;
    }

    private static FileOutline extractFileOutline(
            Path file,
            String rel,
            CompilationUnitTree unit,
            SourcePositions positions) {
        boolean isTest = rel.contains("/src/test/") || rel.startsWith("src/test/");
        String pkgName = unit.getPackageName() != null ? unit.getPackageName().toString() : "";
        int pkgEnd = unit.getPackage() != null
                ? Math.max(0, (int) positions.getEndPosition(unit, unit.getPackage()))
                : 0;
        int lastImportEnd = pkgEnd;
        List<String> imports = new ArrayList<>();
        for (ImportTree imp : unit.getImports()) {
            int end = (int) positions.getEndPosition(unit, imp);
            if (end > lastImportEnd) {
                lastImportEnd = end;
            }
            if (imp.getQualifiedIdentifier() != null) {
                String q = imp.getQualifiedIdentifier().toString();
                imports.add(imp.isStatic() ? "static " + q : q);
            }
        }

        FileAstExtractor extractor = new FileAstExtractor(unit, positions, unit.getLineMap());
        extractor.scan(unit, null);
        return new FileOutline(
                file,
                rel,
                pkgName,
                pkgEnd,
                lastImportEnd,
                imports,
                isTest,
                extractor.types,
                extractor.referencedIdentifiers,
                extractor.memberCalls);
    }

    public static String formatFileBlock(RankedFile rf) {
        FileOutline fo = rf.outline();
        StringBuilder sb = new StringBuilder();
        sb.append(fo.relativePath());
        if (rf.inboundCount() > 0) {
            sb.append(" [used_by: ").append(rf.inboundCount()).append("]");
        }
        sb.append('\n');

        for (TypeOutline type : fo.types()) {
            sb.append("  ");
            if (!type.annotations().isEmpty()) {
                sb.append(String.join(" ", type.annotations())).append(' ');
            }
            sb.append(type.kind()).append(' ').append(type.name());
            if (!type.headerClause().isEmpty()) {
                sb.append(' ').append(type.headerClause());
            }
            sb.append('\n');
            int sigLimit = Math.min(18, type.signatures().size());
            for (int i = 0; i < sigLimit; i++) {
                sb.append("    ").append(type.signatures().get(i)).append('\n');
            }
            if (type.signatures().size() > sigLimit) {
                sb.append("    ...(+").append(type.signatures().size() - sigLimit).append(" more methods)\n");
            }
        }
        if (!rf.internalCalls().isEmpty()) {
            List<String> capped = new ArrayList<>(rf.internalCalls());
            if (capped.size() > 10) {
                capped = capped.subList(0, 10);
            }
            sb.append("  calls: ").append(String.join(", ", capped)).append('\n');
        }
        return sb.toString();
    }

    private static List<Path> collectJavaFiles(Path root) throws IOException {
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(root)) {
                    String name = dir.getFileName().toString();
                    if (IGNORED_DIRS.contains(name) || name.startsWith(".")) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (file.getFileName().toString().endsWith(".java")) {
                    files.add(file);
                    if (files.size() >= MAX_FILES) {
                        return FileVisitResult.TERMINATE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return files;
    }

    private static final class InMemoryJavaFile extends SimpleJavaFileObject {
        private final String code;

        InMemoryJavaFile(Path path, String code) {
            super(path.toUri(), Kind.SOURCE);
            this.code = code;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return code;
        }
    }

    private static final class FileAstExtractor extends TreeScanner<Void, Void> {

        private final CompilationUnitTree unit;
        private final SourcePositions positions;
        private final LineMap lineMap;

        final List<TypeOutline> types = new ArrayList<>();
        final Set<String> referencedIdentifiers = new LinkedHashSet<>();
        final Set<String> memberCalls = new LinkedHashSet<>();

        private final Map<String, String> fieldTypes = new HashMap<>();

        FileAstExtractor(CompilationUnitTree unit, SourcePositions positions, LineMap lineMap) {
            this.unit = unit;
            this.positions = positions;
            this.lineMap = lineMap;
        }

        @Override
        public Void visitClass(ClassTree node, Void unused) {
            String name = node.getSimpleName().toString();
            if (name.isEmpty()) {
                return super.visitClass(node, unused);
            }

            String kind = switch (node.getKind()) {
                case INTERFACE -> "interface";
                case ENUM -> "enum";
                case RECORD -> "record";
                case ANNOTATION_TYPE -> "@interface";
                default -> "class";
            };

            int classStart = Math.max(0, (int) positions.getStartPosition(unit, node));
            int classEnd = Math.max(classStart, (int) positions.getEndPosition(unit, node));
            int classStartLine = lineOf(classStart);
            int classEndLine = lineOf(Math.max(0, classEnd - 1));

            List<String> annotations = extractAnnotations(node.getModifiers().getAnnotations());
            StringBuilder clause = new StringBuilder();
            if (node.getExtendsClause() != null) {
                String ext = compactType(node.getExtendsClause().toString());
                clause.append("extends ").append(ext);
                recordTypeTokens(ext);
            }
            if (!node.getImplementsClause().isEmpty()) {
                if (!clause.isEmpty()) {
                    clause.append(' ');
                }
                List<String> impls = new ArrayList<>();
                for (Tree impl : node.getImplementsClause()) {
                    String s = compactType(impl.toString());
                    impls.add(s);
                    recordTypeTokens(s);
                }
                clause.append("implements ").append(String.join(", ", impls));
            }

            List<String> fieldDecls = new ArrayList<>();
            for (Tree member : node.getMembers()) {
                if (member instanceof VariableTree vt && vt.getType() != null) {
                    String compactFieldType = compactType(vt.getType().toString());
                    String tName = simpleTypeName(vt.getType().toString());
                    fieldTypes.put(vt.getName().toString(), tName);
                    fieldDecls.add(compactFieldType + " " + vt.getName());
                    recordTypeTokens(vt.getType().toString());
                }
            }

            List<String> sigs = new ArrayList<>();
            List<MemberSpan> spans = new ArrayList<>();
            for (Tree member : node.getMembers()) {
                if (member instanceof MethodTree mt) {
                    int mStart = Math.max(0, (int) positions.getStartPosition(unit, mt));
                    int mEnd = Math.max(mStart, (int) positions.getEndPosition(unit, mt));
                    int mStartLine = lineOf(mStart);
                    int mEndLine = lineOf(Math.max(0, mEnd - 1));
                    String rawName = mt.getName().toString();
                    boolean isCtor = "<init>".equals(rawName);
                    String mName = isCtor ? name : rawName;
                    String formatted = formatMethodSignature(name, mt);

                    // Always record exact MemberSpan (even for getters/boilerplate) so AST splicing can target any method
                    spans.add(new MemberSpan(
                            isCtor ? "constructor" : "method",
                            mName,
                            formatted,
                            mStart,
                            mEnd,
                            mStartLine,
                            mEndLine));

                    if (isTrivialGetterOrSetter(mt) || isBoilerplateMethod(mt)) {
                        scan(mt.getBody(), null);
                        continue;
                    }
                    if (!formatted.isEmpty()) {
                        sigs.add(formatted);
                    }
                    if (mt.getReturnType() != null) {
                        recordTypeTokens(mt.getReturnType().toString());
                    }
                    for (VariableTree param : mt.getParameters()) {
                        if (param.getType() != null) {
                            String pType = simpleTypeName(param.getType().toString());
                            fieldTypes.putIfAbsent(param.getName().toString(), pType);
                            recordTypeTokens(param.getType().toString());
                        }
                    }
                    scan(mt.getBody(), null);
                }
            }

            types.add(new TypeOutline(
                    kind,
                    name,
                    clause.toString(),
                    annotations,
                    fieldDecls,
                    sigs,
                    spans,
                    classStart,
                    classEnd,
                    classStartLine,
                    classEndLine));

            for (Tree member : node.getMembers()) {
                if (member instanceof ClassTree nested) {
                    visitClass(nested, null);
                }
            }
            return null;
        }

        @Override
        public Void visitNewClass(NewClassTree node, Void unused) {
            if (node.getIdentifier() != null) {
                recordTypeTokens(node.getIdentifier().toString());
            }
            return super.visitNewClass(node, unused);
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
            ExpressionTree select = node.getMethodSelect();
            if (select instanceof MemberSelectTree mst) {
                String method = mst.getIdentifier().toString();
                String expr = mst.getExpression().toString();
                if (expr.matches("[A-Z][A-Za-z0-9_]*")) {
                    memberCalls.add(expr + "." + method);
                    referencedIdentifiers.add(expr);
                } else {
                    String resolvedType = fieldTypes.get(expr);
                    if (resolvedType != null && !resolvedType.isEmpty()) {
                        memberCalls.add(resolvedType + "." + method);
                        referencedIdentifiers.add(resolvedType);
                    }
                }
            }
            return super.visitMethodInvocation(node, unused);
        }

        @Override
        public Void visitIdentifier(IdentifierTree node, Void unused) {
            String id = node.getName().toString();
            if (!id.isEmpty() && Character.isUpperCase(id.charAt(0))) {
                referencedIdentifiers.add(id);
            }
            return null;
        }

        private int lineOf(int offset) {
            if (lineMap == null || offset < 0) {
                return 1;
            }
            try {
                return Math.max(1, (int) lineMap.getLineNumber(offset));
            } catch (Exception e) {
                return 1;
            }
        }

        private void recordTypeTokens(String typeText) {
            if (typeText == null || typeText.isBlank()) {
                return;
            }
            for (String token : typeText.split("[^A-Za-z0-9_]+")) {
                if (!token.isEmpty() && Character.isUpperCase(token.charAt(0))) {
                    referencedIdentifiers.add(token);
                }
            }
        }

        private static String formatMethodSignature(String ownerName, MethodTree mt) {
            String mName = mt.getName().toString();
            boolean isCtor = "<init>".equals(mName);
            String displayName = isCtor ? ownerName : mName;

            List<String> anns = extractAnnotations(mt.getModifiers().getAnnotations());
            StringBuilder sb = new StringBuilder();
            if (!anns.isEmpty()) {
                sb.append(String.join(" ", anns)).append(' ');
            }
            sb.append(displayName).append('(');
            List<? extends VariableTree> params = mt.getParameters();
            for (int i = 0; i < params.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                VariableTree p = params.get(i);
                sb.append(compactType(p.getType().toString())).append(' ').append(p.getName());
            }
            sb.append(')');
            if (!isCtor && mt.getReturnType() != null) {
                sb.append(" -> ").append(compactType(mt.getReturnType().toString()));
            }
            return sb.toString();
        }

        private static List<String> extractAnnotations(List<? extends AnnotationTree> annotations) {
            List<String> out = new ArrayList<>();
            for (AnnotationTree ann : annotations) {
                String name = ann.getAnnotationType().toString();
                int dot = name.lastIndexOf('.');
                String simple = dot >= 0 ? name.substring(dot + 1) : name;
                if (!"SuppressWarnings".equals(simple)) {
                    out.add("@" + simple);
                }
            }
            return out;
        }

        private static boolean isBoilerplateMethod(MethodTree mt) {
            return BOILERPLATE_METHODS.contains(mt.getName().toString());
        }

        private static boolean isTrivialGetterOrSetter(MethodTree mt) {
            BlockTree body = mt.getBody();
            if (body == null) {
                return false;
            }
            List<? extends StatementTree> stmts = body.getStatements();
            if (stmts.size() != 1) {
                return false;
            }
            String name = mt.getName().toString();
            StatementTree only = stmts.get(0);
            if ((name.startsWith("get") || name.startsWith("is")) && mt.getParameters().isEmpty()
                    && only instanceof ReturnTree) {
                return true;
            }
            return name.startsWith("set") && mt.getParameters().size() == 1
                    && only.toString().trim().startsWith("this.");
        }

        private static String compactType(String raw) {
            return raw.replaceAll("\\b[a-z_][a-z0-9_]*\\.", "").replaceAll("\\s+", " ").trim();
        }

        private static String simpleTypeName(String raw) {
            String compact = compactType(raw);
            int generic = compact.indexOf('<');
            if (generic > 0) {
                compact = compact.substring(0, generic);
            }
            int arr = compact.indexOf('[');
            if (arr > 0) {
                compact = compact.substring(0, arr);
            }
            return compact.trim();
        }
    }
}
