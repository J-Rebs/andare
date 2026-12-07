package com.andare.lang.java;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;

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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Deterministic, zero-LLM-token, ultra-dense Java 21 AST repository map extractor
 * built on the JDK's built-in {@link JavacTask} and {@link TreeScanner}.
 *
 * <p>Strips package/import boilerplate, comments, method bodies, trivial getters/setters,
 * and visibility modifiers while preserving relative file paths, type hierarchies,
 * behavioral annotations, constructor/method signatures, internal {@code calls:} edges,
 * and centrality-ranked hub ordering ({@code used_by} + PageRank).
 */
public final class JavaAstRepoMapper {

    private static final Set<String> IGNORED_DIRS = Set.of(
            ".git", "target", "build", ".gradle", "node_modules", ".idea", ".vscode", ".andare");
    private static final Set<String> BOILERPLATE_METHODS = Set.of("toString", "hashCode", "equals");
    private static final int MAX_FILES = 400;

    private final Map<Path, CachedFileAst> astCache = new ConcurrentHashMap<>();

    public record TypeOutline(
            String kind,
            String name,
            String headerClause,
            List<String> annotations,
            List<String> signatures) {}

    public record FileOutline(
            Path file,
            String relativePath,
            boolean isTest,
            List<TypeOutline> types,
            Set<String> rawReferencedIdentifiers,
            Set<String> rawMemberCalls) {}

    private record CachedFileAst(FileTime lastModified, FileOutline outline) {}

    public record RankedFile(
            FileOutline outline,
            Set<String> internalCalls,
            int inboundCount,
            double centralityScore) {}

    /**
     * Parses (incrementally using mtime cache) and ranks all Java source files in {@code projectRoot},
     * formatting an ultra-dense AST repo map within {@code maxChars}.
     */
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

        // Index all non-test project type names -> defining file relative path
        Map<String, String> typeNameToRelPath = new LinkedHashMap<>();
        for (FileOutline fo : outlines) {
            if (fo.isTest()) {
                continue;
            }
            for (TypeOutline t : fo.types()) {
                typeNameToRelPath.putIfAbsent(t.name(), fo.relativePath());
            }
        }

        // Resolve internal outbound edges per file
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

        // Compute lightweight 4-iteration PageRank centrality over the internal dependency graph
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
        List<FileOutline> results = new ArrayList<>(files.size());
        for (CompilationUnitTree unit : units) {
            Path file = uriToPath.get(unit.getSourceFile().toUri());
            if (file == null) {
                continue;
            }
            String rel = root.relativize(file).toString().replace('\\', '/');
            boolean isTest = rel.contains("/src/test/") || rel.startsWith("src/test/");
            FileAstExtractor extractor = new FileAstExtractor();
            extractor.scan(unit, null);
            results.add(new FileOutline(
                    file,
                    rel,
                    isTest,
                    extractor.types,
                    extractor.referencedIdentifiers,
                    extractor.memberCalls));
        }
        return results;
    }

    private static String formatFileBlock(RankedFile rf) {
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
            for (String sig : type.signatures()) {
                sb.append("    ").append(sig).append('\n');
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

    /**
     * AST visitor that extracts compressed type outlines, method signatures, and
     * outbound type/method references while skipping imports, bodies, and trivial getters/setters.
     */
    private static final class FileAstExtractor extends TreeScanner<Void, Void> {

        final List<TypeOutline> types = new ArrayList<>();
        final Set<String> referencedIdentifiers = new LinkedHashSet<>();
        final Set<String> memberCalls = new LinkedHashSet<>();

        private final Map<String, String> fieldTypes = new HashMap<>();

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

            // Collect field variable -> simple type mappings so field.method() calls map to Type.method
            for (Tree member : node.getMembers()) {
                if (member instanceof VariableTree vt && vt.getType() != null) {
                    String tName = simpleTypeName(vt.getType().toString());
                    fieldTypes.put(vt.getName().toString(), tName);
                    recordTypeTokens(vt.getType().toString());
                }
            }

            List<String> sigs = new ArrayList<>();
            for (Tree member : node.getMembers()) {
                if (member instanceof MethodTree mt) {
                    if (isTrivialGetterOrSetter(mt) || isBoilerplateMethod(mt)) {
                        scan(mt.getBody(), null);
                        continue;
                    }
                    String formatted = formatMethodSignature(name, mt);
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

            types.add(new TypeOutline(kind, name, clause.toString(), annotations, sigs));

            // Visit nested types cleanly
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
