package com.andare.lang.java;

import com.andare.lang.java.JavaAstRepoMapper.FileOutline;
import com.andare.lang.java.JavaAstRepoMapper.MemberSpan;
import com.andare.lang.java.JavaAstRepoMapper.ParseCheckResult;
import com.andare.lang.java.JavaAstRepoMapper.TypeOutline;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Deterministic AST character-offset splicer for Java 21 source files.
 *
 * <p>Uses {@link JavaAstRepoMapper#parseSingleSource} ({@code JavacTask} + {@code SourcePositions})
 * to splice methods, class members, line spans, and {@code import} statements by exact offsets—
 * never requiring a compact 1.7B model to reproduce existing code in a {@code SEARCH} block—and
 * validates syntax immediately in memory.
 */
public final class JavaAstSplicer {

    public enum Operation {
        REPLACE_SYMBOL,
        INSERT_MEMBER,
        REPLACE_LINES,
        NEW_FILE;

        public static Operation fromString(String raw, boolean fileExists) {
            if (raw == null || raw.isBlank()) {
                return fileExists ? INSERT_MEMBER : NEW_FILE;
            }
            String norm = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
            return switch (norm) {
                case "REPLACE_SYMBOL", "EDIT_METHOD", "REPLACE_METHOD" -> fileExists ? REPLACE_SYMBOL : NEW_FILE;
                case "INSERT_MEMBER", "ADD_METHOD", "ADD_MEMBER" -> fileExists ? INSERT_MEMBER : NEW_FILE;
                case "REPLACE_LINES", "SPLICE_LINES" -> fileExists ? REPLACE_LINES : NEW_FILE;
                case "NEW_FILE", "CREATE_FILE" -> NEW_FILE;
                default -> fileExists ? REPLACE_SYMBOL : NEW_FILE;
            };
        }
    }

    public record SpliceRequest(
            Operation operation,
            String targetSymbol,
            int startLine,
            int endLine,
            List<String> importsToAdd,
            String javaCode) {}

    public record SpliceResult(
            String splicedSource,
            List<String> syntaxErrors,
            String appliedOperationSummary) {
        public boolean isSyntaxValid() {
            return syntaxErrors == null || syntaxErrors.isEmpty();
        }
    }

    private static final Pattern FENCE_OPEN = Pattern.compile("(?s)^\\s*```[a-zA-Z0-9_-]*\\s*\\n");
    private static final Pattern FENCE_CLOSE = Pattern.compile("(?s)\\n\\s*```\\s*$");
    private static final Pattern IMPORT_LINE =
            Pattern.compile("^\\s*import\\s+((?:static\\s+)?[a-zA-Z0-9_.*]+)\\s*;\\s*$");
    private static final Pattern PACKAGE_LINE =
            Pattern.compile("^\\s*package\\s+([a-zA-Z0-9_.]+)\\s*;\\s*$");
    private static final Pattern METHOD_HEADER_ARITY =
            Pattern.compile("([A-Za-z_$][A-Za-z0-9_$]*)\\s*\\(([^)]*)\\)");

    public SpliceResult splice(
            Path workspaceRoot,
            Path targetFile,
            String relativePath,
            boolean fileExists,
            String existingSource,
            SpliceRequest request) throws IOException {
        Operation op = request.operation() != null
                ? request.operation()
                : (fileExists ? Operation.REPLACE_SYMBOL : Operation.NEW_FILE);
        if (!fileExists || existingSource == null || existingSource.isBlank()) {
            op = Operation.NEW_FILE;
        }

        Set<String> allImports = new LinkedHashSet<>();
        if (request.importsToAdd() != null) {
            for (String imp : request.importsToAdd()) {
                String cleaned = cleanImportSpec(imp);
                if (!cleaned.isEmpty()) {
                    allImports.add(cleaned);
                }
            }
        }

        String rawCode = stripMarkdownFences(request.javaCode());
        if (op == Operation.NEW_FILE) {
            String assembled = assembleNewFile(relativePath, rawCode, allImports);
            ParseCheckResult check = JavaAstRepoMapper.parseSingleSource(workspaceRoot, targetFile, assembled);
            List<String> errors = collectSemanticAndCompileErrors(
                    workspaceRoot, relativePath, "", assembled, check);
            return new SpliceResult(assembled, errors, "NEW_FILE " + relativePath);
        }

        // For member/line edits inside an existing file, hoist any accidental top-level package/import lines
        String memberCode = hoistStrayImportsAndPackage(rawCode, allImports);
        String baseSource = existingSource.replace("\r\n", "\n");
        ParseCheckResult initialParse = JavaAstRepoMapper.parseSingleSource(workspaceRoot, targetFile, baseSource);
        FileOutline outline = initialParse.outline();
        if (outline == null || outline.types().isEmpty()) {
            throw new IOException("Cannot AST-splice " + relativePath + ": no Java type declaration found.");
        }

        String splicedBody;
        String summary;

        if (op == Operation.REPLACE_LINES && request.startLine() > 0 && request.endLine() >= request.startLine()) {
            splicedBody = spliceLines(baseSource, request.startLine(), request.endLine(), memberCode);
            summary = "REPLACE_LINES L" + request.startLine() + "-L" + request.endLine();
        } else if (op == Operation.REPLACE_SYMBOL) {
            MemberSpan targetSpan = findTargetMember(outline, request.targetSymbol(), memberCode);
            if (targetSpan != null) {
                String indented = indentForMember(baseSource, targetSpan.startOffset(), memberCode);
                splicedBody = baseSource.substring(0, targetSpan.startOffset())
                        + indented
                        + baseSource.substring(targetSpan.endOffset());
                summary = "REPLACE_SYMBOL " + targetSpan.name() + " (L" + targetSpan.startLine() + "-L" + targetSpan.endLine() + ")";
            } else {
                // Never silently append a class-level or missing-symbol REPLACE_SYMBOL blob at the bottom of the class
                List<String> existingMethods = outline.types().stream()
                        .flatMap(t -> t.memberSpans().stream().map(MemberSpan::name))
                        .distinct()
                        .limit(15)
                        .toList();
                return new SpliceResult(
                        baseSource,
                        List.of("Target symbol '" + request.targetSymbol() + "' not found in " + relativePath
                                + " (existing members: " + String.join(", ", existingMethods)
                                + "). Use an exact existing method name for REPLACE_SYMBOL, or use INSERT_MEMBER for a single new method."),
                        "REJECTED REPLACE_SYMBOL " + request.targetSymbol());
            }
        } else {
            // INSERT_MEMBER: check if an identical method/constructor name + arity already exists
            String inferredMethodName = extractDeclaredMethodName(memberCode);
            MemberSpan duplicate = inferredMethodName.isEmpty()
                    ? null
                    : findExactOverload(outline, inferredMethodName, countDeclaredParams(memberCode));
            if (duplicate != null) {
                String indented = indentForMember(baseSource, duplicate.startOffset(), memberCode);
                splicedBody = baseSource.substring(0, duplicate.startOffset())
                        + indented
                        + baseSource.substring(duplicate.endOffset());
                summary = "REPLACE_SYMBOL " + duplicate.name() + " (existing overload)";
            } else {
                TypeOutline owner = resolveOwnerType(outline, request.targetSymbol());
                splicedBody = insertBeforeClassClose(baseSource, owner, memberCode);
                summary = "INSERT_MEMBER into " + owner.name();
            }
        }

        String withImports = spliceMissingImports(workspaceRoot, targetFile, splicedBody, allImports);
        ParseCheckResult finalCheck = JavaAstRepoMapper.parseSingleSource(workspaceRoot, targetFile, withImports);
        List<String> errors = collectSemanticAndCompileErrors(
                workspaceRoot, relativePath, baseSource, withImports, finalCheck);
        return new SpliceResult(withImports, errors, summary);
    }

    private static String assembleNewFile(String relativePath, String rawCode, Set<String> importsToAdd) {
        String code = rawCode.replace("\r\n", "\n").trim();
        String expectedPkg = inferPackageFromRelativePath(relativePath);

        List<String> bodyLines = new ArrayList<>();
        String declaredPkg = "";
        for (String line : code.split("\n", -1)) {
            Matcher pm = PACKAGE_LINE.matcher(line);
            if (pm.matches() && bodyLines.isEmpty()) {
                declaredPkg = pm.group(1);
                continue;
            }
            Matcher im = IMPORT_LINE.matcher(line);
            if (im.matches() && bodyLines.isEmpty()) {
                importsToAdd.add(im.group(1).trim());
                continue;
            }
            bodyLines.add(line);
        }

        String effectivePkg = !expectedPkg.isEmpty() ? expectedPkg : declaredPkg;
        StringBuilder sb = new StringBuilder();
        if (!effectivePkg.isEmpty()) {
            sb.append("package ").append(effectivePkg).append(";\n\n");
        }
        if (!importsToAdd.isEmpty()) {
            for (String imp : importsToAdd) {
                if (!effectivePkg.isEmpty() && isSamePackageImport(effectivePkg, imp)) {
                    continue;
                }
                sb.append("import ").append(imp).append(";\n");
            }
            sb.append('\n');
        }
        sb.append(String.join("\n", bodyLines).trim()).append('\n');
        return sb.toString();
    }

    private static String spliceMissingImports(
            Path workspaceRoot,
            Path targetFile,
            String source,
            Set<String> importsToAdd) throws IOException {
        if (importsToAdd.isEmpty()) {
            return source;
        }
        ParseCheckResult parsed = JavaAstRepoMapper.parseSingleSource(workspaceRoot, targetFile, source);
        FileOutline outline = parsed.outline();
        if (outline == null) {
            return source;
        }
        Set<String> existing = new LinkedHashSet<>(outline.imports());
        String pkg = outline.packageName();
        List<String> toInsert = new ArrayList<>();
        for (String candidate : importsToAdd) {
            if (candidate.startsWith("java.lang.") && !candidate.substring("java.lang.".length()).contains(".")) {
                continue;
            }
            if (!pkg.isEmpty() && isSamePackageImport(pkg, candidate)) {
                continue;
            }
            if (!existing.contains(candidate)) {
                toInsert.add("import " + candidate + ";");
            }
        }
        if (toInsert.isEmpty()) {
            return source;
        }

        int insertAt = outline.lastImportEndOffset() > 0
                ? outline.lastImportEndOffset()
                : outline.packageEndOffset();
        insertAt = Math.max(0, Math.min(insertAt, source.length()));

        String block = (insertAt > 0 ? "\n" : "") + String.join("\n", toInsert) + (insertAt == 0 ? "\n\n" : "");
        return source.substring(0, insertAt) + block + source.substring(insertAt);
    }

    private static boolean isSamePackageImport(String pkg, String imp) {
        if (imp.startsWith("static ") || imp.endsWith(".*")) {
            return false;
        }
        int lastDot = imp.lastIndexOf('.');
        return lastDot > 0 && pkg.equals(imp.substring(0, lastDot));
    }

    private static String inferPackageFromRelativePath(String relativePath) {
        if (relativePath == null) {
            return "";
        }
        String norm = relativePath.replace('\\', '/');
        for (String prefix : List.of("src/main/java/", "src/test/java/")) {
            int idx = norm.indexOf(prefix);
            if (idx >= 0) {
                String after = norm.substring(idx + prefix.length());
                int slash = after.lastIndexOf('/');
                if (slash > 0) {
                    return after.substring(0, slash).replace('/', '.');
                }
                return "";
            }
        }
        return "";
    }

    private static MemberSpan findTargetMember(FileOutline outline, String rawTarget, String javaCode) {
        String memberName = extractSimpleMemberName(rawTarget);
        if (memberName.isEmpty()) {
            memberName = extractDeclaredMethodName(javaCode);
        }
        if (memberName.isEmpty()) {
            return null;
        }
        int codeArity = countDeclaredParams(javaCode);

        List<MemberSpan> candidates = new ArrayList<>();
        for (TypeOutline t : outline.types()) {
            for (MemberSpan ms : t.memberSpans()) {
                if (ms.name().equals(memberName)) {
                    candidates.add(ms);
                }
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        if (candidates.size() == 1) {
            return candidates.get(0);
        }
        if (codeArity >= 0) {
            for (MemberSpan ms : candidates) {
                if (countSignatureParams(ms.signature()) == codeArity) {
                    return ms;
                }
            }
        }
        // Fallback: choose the overload with the largest character span (the main implementation)
        MemberSpan largest = candidates.get(0);
        for (MemberSpan ms : candidates) {
            if ((ms.endOffset() - ms.startOffset()) > (largest.endOffset() - largest.startOffset())) {
                largest = ms;
            }
        }
        return largest;
    }

    private static MemberSpan findExactOverload(FileOutline outline, String methodName, int arity) {
        if (arity < 0) {
            return null;
        }
        for (TypeOutline t : outline.types()) {
            for (MemberSpan ms : t.memberSpans()) {
                if (ms.name().equals(methodName) && countSignatureParams(ms.signature()) == arity) {
                    return ms;
                }
            }
        }
        return null;
    }

    private static TypeOutline resolveOwnerType(FileOutline outline, String rawTarget) {
        if (rawTarget != null && !rawTarget.isBlank()) {
            String ownerPart = rawTarget.contains("#")
                    ? rawTarget.substring(0, rawTarget.indexOf('#')).trim()
                    : rawTarget.trim();
            int dot = ownerPart.lastIndexOf('.');
            if (dot >= 0) {
                ownerPart = ownerPart.substring(dot + 1);
            }
            for (TypeOutline t : outline.types()) {
                if (t.name().equals(ownerPart)) {
                    return t;
                }
            }
        }
        return outline.types().get(0);
    }

    private static String insertBeforeClassClose(String source, TypeOutline owner, String memberCode)
            throws IOException {
        int closeBraceIdx = source.lastIndexOf('}', Math.min(source.length() - 1, owner.endOffset() - 1));
        if (closeBraceIdx < owner.startOffset()) {
            throw new IOException("Could not locate closing brace of type " + owner.name());
        }
        String indented = ensureMemberIndentation(memberCode, "    ");
        String prefix = source.substring(0, closeBraceIdx);
        String sep = prefix.endsWith("\n\n") ? "" : (prefix.endsWith("\n") ? "\n" : "\n\n");
        return prefix + sep + indented + "\n" + source.substring(closeBraceIdx);
    }

    private static String spliceLines(String source, int startLine, int endLine, String replacement) {
        String[] lines = source.split("\n", -1);
        int s = Math.max(1, Math.min(startLine, lines.length));
        int e = Math.max(s, Math.min(endLine, lines.length));
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i < s; i++) {
            sb.append(lines[i - 1]).append('\n');
        }
        String cleanRep = replacement.endsWith("\n")
                ? replacement.substring(0, replacement.length() - 1)
                : replacement;
        sb.append(cleanRep).append('\n');
        for (int i = e + 1; i <= lines.length; i++) {
            sb.append(lines[i - 1]);
            if (i < lines.length) {
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private static String indentForMember(String source, int startOffset, String memberCode) {
        int lineStart = source.lastIndexOf('\n', Math.max(0, startOffset - 1)) + 1;
        String leadingIndent = "";
        if (startOffset > lineStart) {
            String between = source.substring(lineStart, startOffset);
            if (between.isBlank()) {
                leadingIndent = between;
            }
        }
        String trimmed = memberCode.trim();
        if (leadingIndent.isEmpty()) {
            return trimmed;
        }
        String[] lines = trimmed.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i == 0) {
                // startOffset already sits right after leadingIndent on line 1
                sb.append(lines[0].stripLeading());
            } else {
                String ln = lines[i];
                if (ln.isBlank()) {
                    sb.append('\n');
                } else if (ln.startsWith(leadingIndent)) {
                    sb.append('\n').append(ln);
                } else {
                    sb.append('\n').append(leadingIndent).append(ln);
                }
            }
        }
        return sb.toString();
    }

    private static String ensureMemberIndentation(String memberCode, String indent) {
        String trimmed = memberCode.trim();
        String[] lines = trimmed.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            String ln = lines[i];
            if (!ln.isBlank()) {
                sb.append(ln.startsWith(indent) ? ln : indent + ln);
            }
        }
        return sb.toString();
    }

    private static String hoistStrayImportsAndPackage(String rawCode, Set<String> importsDest) {
        String[] lines = rawCode.replace("\r\n", "\n").split("\n", -1);
        List<String> kept = new ArrayList<>();
        for (String line : lines) {
            if (PACKAGE_LINE.matcher(line).matches()) {
                continue;
            }
            Matcher im = IMPORT_LINE.matcher(line);
            if (im.matches()) {
                importsDest.add(im.group(1).trim());
                continue;
            }
            kept.add(line);
        }
        return String.join("\n", kept).trim();
    }

    private static String extractSimpleMemberName(String rawTarget) {
        if (rawTarget == null || rawTarget.isBlank()) {
            return "";
        }
        String s = rawTarget.trim();
        int paren = s.indexOf('(');
        if (paren > 0) {
            s = s.substring(0, paren).trim();
        }
        int hash = s.lastIndexOf('#');
        if (hash >= 0) {
            return s.substring(hash + 1).trim();
        }
        int dot = s.lastIndexOf('.');
        if (dot >= 0) {
            s = s.substring(dot + 1).trim();
        }
        // If PascalCase without # or (, user/model may have passed a ClassName rather than methodName
        if (!s.isEmpty() && Character.isUpperCase(s.charAt(0))) {
            return "";
        }
        return s;
    }

    private static String extractDeclaredMethodName(String javaCode) {
        String stripped = JavaSourceParser.stripCommentsAndStrings(javaCode);
        Matcher m = METHOD_HEADER_ARITY.matcher(stripped);
        while (m.find()) {
            String candidate = m.group(1);
            if (!Set.of("if", "for", "while", "switch", "catch", "synchronized", "return", "new").contains(candidate)) {
                return candidate;
            }
        }
        return "";
    }

    private static int countDeclaredParams(String javaCode) {
        String stripped = JavaSourceParser.stripCommentsAndStrings(javaCode);
        Matcher m = METHOD_HEADER_ARITY.matcher(stripped);
        while (m.find()) {
            String candidate = m.group(1);
            if (!Set.of("if", "for", "while", "switch", "catch", "synchronized", "return", "new").contains(candidate)) {
                String inside = m.group(2).trim();
                return countTopLevelCommas(inside);
            }
        }
        return -1;
    }

    private static int countSignatureParams(String signature) {
        if (signature == null) {
            return -1;
        }
        int open = signature.indexOf('(');
        int close = signature.lastIndexOf(')');
        if (open < 0 || close < open) {
            return -1;
        }
        return countTopLevelCommas(signature.substring(open + 1, close).trim());
    }

    private static int countTopLevelCommas(String paramList) {
        if (paramList.isEmpty()) {
            return 0;
        }
        int depth = 0;
        int count = 1;
        for (int i = 0; i < paramList.length(); i++) {
            char c = paramList.charAt(i);
            if (c == '<' || c == '(' || c == '[') {
                depth++;
            } else if (c == '>' || c == ')' || c == ']') {
                depth = Math.max(0, depth - 1);
            } else if (c == ',' && depth == 0) {
                count++;
            }
        }
        return count;
    }

    public static String stripMarkdownFences(String raw) {
        if (raw == null) {
            return "";
        }
        String s = FENCE_OPEN.matcher(raw).replaceFirst("");
        s = FENCE_CLOSE.matcher(s).replaceFirst("");
        return s.trim();
    }

    private static String cleanImportSpec(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.startsWith("import ")) {
            s = s.substring("import ".length()).trim();
        }
        if (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }

    /**
     * Combines syntax diagnostics, deterministic AST duplicate-member/duplicate-type checks,
     * and (when compiled workspace classes are available) an in-memory JDK 21 {@code javac}
     * type-check so bogus types, duplicate constructors, and invalid {@code @Override}
     * annotations are caught before showing {@code [y/N]}.
     */
    private static List<String> collectSemanticAndCompileErrors(
            Path workspaceRoot,
            String relativePath,
            String previousSource,
            String candidateSource,
            ParseCheckResult parseCheck) {
        List<String> errors = new ArrayList<>();
        if (parseCheck != null && parseCheck.syntaxErrors() != null) {
            errors.addAll(parseCheck.syntaxErrors());
        }
        if (!errors.isEmpty()) {
            return List.copyOf(errors);
        }

        FileOutline outline = parseCheck != null ? parseCheck.outline() : null;
        if (outline != null) {
            // 1. Reject duplicate type names (e.g. nested `record ChatMessage` inside `record ChatMessage`)
            Set<String> seenTypes = new HashSet<>();
            for (TypeOutline t : outline.types()) {
                if (!seenTypes.add(t.name())) {
                    errors.add("Duplicate type declaration '" + t.name() + "' in " + relativePath
                            + " (do not redeclare the enclosing class/record inside javaCode).");
                }
                // 2. Reject duplicate method or constructor signatures in the same type
                Set<String> seenSignatures = new HashSet<>();
                for (MemberSpan ms : t.memberSpans()) {
                    String normSig = normalizeMemberKey(ms);
                    if (!seenSignatures.add(normSig)) {
                        errors.add("Duplicate member '" + ms.signature() + "' in " + t.name()
                                + " (L" + ms.startLine() + "). Use REPLACE_SYMBOL on the existing member instead.");
                    }
                }
            }
        }
        if (!errors.isEmpty()) {
            return List.copyOf(errors);
        }

        // 3. Fast in-memory javac type-check when workspace target/classes (or build/classes) exists
        if (workspaceRoot != null && outline != null && hasCompiledClasses(workspaceRoot)) {
            errors.addAll(typeCheckInMemory(workspaceRoot, relativePath, outline.packageName(), previousSource, candidateSource));
        }
        return List.copyOf(errors);
    }

    private static String normalizeMemberKey(MemberSpan ms) {
        String sig = ms.signature() == null ? "" : ms.signature();
        int open = sig.indexOf('(');
        int close = sig.lastIndexOf(')');
        if (open < 0 || close < open) {
            return ms.name() + "()";
        }
        String inside = sig.substring(open + 1, close).trim();
        if (inside.isEmpty()) {
            return ms.name() + "()";
        }
        List<String> types = new ArrayList<>();
        int depth = 0;
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < inside.length(); i++) {
            char c = inside.charAt(i);
            if (c == '<' || c == '(' || c == '[') {
                depth++;
                cur.append(c);
            } else if (c == '>' || c == ')' || c == ']') {
                depth = Math.max(0, depth - 1);
                cur.append(c);
            } else if (c == ',' && depth == 0) {
                types.add(extractParamTypeOnly(cur.toString()));
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (!cur.isEmpty()) {
            types.add(extractParamTypeOnly(cur.toString()));
        }
        return ms.name() + "(" + String.join(",", types) + ")";
    }

    private static String extractParamTypeOnly(String param) {
        String cleaned = param.trim().replaceAll("@[A-Za-z0-9_.]+(?:\\([^)]*\\))?\\s*", "");
        cleaned = cleaned.replaceFirst("^final\\s+", "").trim();
        int lastSpace = cleaned.lastIndexOf(' ');
        String typePart = lastSpace > 0 ? cleaned.substring(0, lastSpace).trim() : cleaned;
        // Erase generics for JVM erasure duplicate check (e.g. List<String> -> List)
        return typePart.replaceAll("<[^>]*>", "").replaceAll("\\s+", "");
    }

    private static boolean hasCompiledClasses(Path workspaceRoot) {
        return Files.isDirectory(workspaceRoot.resolve("target/classes"))
                || Files.isDirectory(workspaceRoot.resolve("build/classes/java/main"));
    }

    private static List<String> typeCheckInMemory(
            Path workspaceRoot,
            String relativePath,
            String packageName,
            String previousSource,
            String candidateSource) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return List.of();
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager stdManager =
                     compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8);
             InMemoryClassFileManager memManager = new InMemoryClassFileManager(stdManager)) {

            List<String> options = new ArrayList<>();
            options.add("-proc:none");
            options.add("--release");
            options.add("21");
            String cp = buildWorkspaceClasspath(workspaceRoot);
            if (!cp.isEmpty()) {
                options.add("-classpath");
                options.add(cp);
            }
            Path mainSrc = workspaceRoot.resolve("src/main/java");
            if (Files.isDirectory(mainSrc)) {
                options.add("-sourcepath");
                options.add(mainSrc.toAbsolutePath().toString());
            }

            String fileName = relativePath.contains("/")
                    ? relativePath.substring(relativePath.lastIndexOf('/') + 1)
                    : relativePath;
            String pkgPath = (packageName == null || packageName.isBlank())
                    ? ""
                    : packageName.replace('.', '/') + "/";
            URI uri = URI.create("string:///" + pkgPath + fileName);
            JavaFileObject sourceObj = new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return candidateSource;
                }
            };

            JavaCompiler.CompilationTask task = compiler.getTask(
                    new StringWriter(),
                    memManager,
                    diagnostics,
                    options,
                    null,
                    List.of(sourceObj));
            if (Boolean.TRUE.equals(task.call())) {
                return List.of();
            }

            List<String> errors = new ArrayList<>();
            for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
                if (d.getKind() != Diagnostic.Kind.ERROR) {
                    continue;
                }
                String msg = d.getMessage(Locale.ROOT);
                // Avoid false positives when a third-party Maven dep isn't packaged into a shaded jar
                if (msg.contains("package ") && msg.contains(" does not exist")
                        && previousSource != null && !previousSource.isEmpty()) {
                    String missingPkg = msg.replaceFirst("(?s).*package\\s+([A-Za-z0-9_.]+)\\s+does not exist.*", "$1");
                    if (previousSource.contains("import " + missingPkg)) {
                        continue;
                    }
                }
                errors.add("L" + d.getLineNumber() + ": " + msg);
                if (errors.size() >= 6) {
                    break;
                }
            }
            return errors;
        } catch (IOException e) {
            return List.of();
        }
    }

    private static String buildWorkspaceClasspath(Path root) {
        List<String> entries = new ArrayList<>();
        for (String rel : List.of("target/classes", "target/test-classes", "build/classes/java/main")) {
            Path p = root.resolve(rel);
            if (Files.isDirectory(p)) {
                entries.add(p.toAbsolutePath().toString());
            }
        }
        for (String dirName : List.of("target", "build/libs")) {
            Path dir = root.resolve(dirName);
            if (Files.isDirectory(dir)) {
                try (Stream<Path> s = Files.list(dir)) {
                    s.filter(p -> p.getFileName().toString().endsWith(".jar")
                                    && !p.getFileName().toString().startsWith("original-"))
                            .forEach(p -> entries.add(p.toAbsolutePath().toString()));
                } catch (IOException ignored) {
                    // Best-effort jar discovery.
                }
            }
        }
        return String.join(File.pathSeparator, entries);
    }

    private static final class InMemoryClassFileManager extends ForwardingJavaFileManager<StandardJavaFileManager> {
        private InMemoryClassFileManager(StandardJavaFileManager fileManager) {
            super(fileManager);
        }

        @Override
        public JavaFileObject getJavaFileForOutput(
                JavaFileManager.Location location,
                String className,
                JavaFileObject.Kind kind,
                FileObject sibling) {
            URI uri = URI.create("mem:///" + className.replace('.', '/') + kind.extension);
            return new SimpleJavaFileObject(uri, kind) {
                @Override
                public OutputStream openOutputStream() {
                    return new ByteArrayOutputStream();
                }
            };
        }
    }
}
