package com.andare.lang.java;

import com.andare.lang.SourceSymbol;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Comment- and string-safe structural Java 21 symbol parser.
 *
 * <p>Replaces comments, string literals, text blocks ({@code """..."""}), and char
 * literals with spaces while preserving {@code \n}, so every character index maps
 * to its exact 1-based line number and brace depth stays accurate.
 */
public final class JavaSourceParser {

    private static final Pattern PACKAGE_PATTERN =
            Pattern.compile("(?m)^\\s*package\\s+([a-zA-Z0-9_.]+)\\s*;");
    private static final Pattern IMPORT_PATTERN =
            Pattern.compile("(?m)^\\s*import\\s+(?:static\\s+)?([a-zA-Z0-9_.*]+)\\s*;");
    private static final Pattern TYPE_DECL_PATTERN =
            Pattern.compile("\\b(class|interface|record|enum)\\s+([A-Za-z_$][A-Za-z0-9_$]*)");
    private static final Pattern CALLABLE_PATTERN =
            Pattern.compile("([A-Za-z_$][A-Za-z0-9_$]*)\\s*\\([^;{}]*\\)\\s*(?:throws\\s+[^{;]+)?(\\{|;)");

    public String extractPackage(String source) {
        if (source == null || source.isBlank()) {
            return "";
        }
        String clean = stripCommentsAndStrings(source);
        Matcher m = PACKAGE_PATTERN.matcher(clean);
        return m.find() ? m.group(1) : "";
    }

    public List<String> extractImports(String source) {
        if (source == null || source.isBlank()) {
            return List.of();
        }
        String clean = stripCommentsAndStrings(source);
        Matcher m = IMPORT_PATTERN.matcher(clean);
        List<String> imports = new ArrayList<>();
        while (m.find()) {
            imports.add(m.group(1));
        }
        return imports;
    }

    public List<SourceSymbol> parseFile(Path file, String source) {
        if (source == null || source.isBlank()) {
            return List.of();
        }
        String clean = stripCommentsAndStrings(source);
        int[] lineStarts = computeLineStarts(source);
        String pkg = extractPackageFromClean(clean);

        List<TypeSpan> types = findTypes(clean, source, lineStarts, pkg);
        List<SourceSymbol> result = new ArrayList<>();
        for (TypeSpan type : types) {
            result.add(type.symbol());
            result.addAll(findCallablesInType(clean, source, lineStarts, type));
        }
        return result;
    }

    private static String extractPackageFromClean(String clean) {
        Matcher m = PACKAGE_PATTERN.matcher(clean);
        return m.find() ? m.group(1) : "";
    }

    private record TypeSpan(
            SourceSymbol symbol,
            int openBraceIdx,
            int closeBraceIdx,
            int depth) {}

    private List<TypeSpan> findTypes(String clean, String raw, int[] lineStarts, String pkg) {
        List<TypeSpan> spans = new ArrayList<>();
        Matcher m = TYPE_DECL_PATTERN.matcher(clean);
        while (m.find()) {
            int keywordIdx = m.start(1);
            // Ignore ".class" literal or "new ..." or parameter references
            if (keywordIdx > 0 && clean.charAt(keywordIdx - 1) == '.') {
                continue;
            }
            if (isInsideParentheses(clean, keywordIdx)) {
                continue;
            }
            String kind = m.group(1);
            String name = m.group(2);
            int openBrace = findTypeBodyOpenBrace(clean, m.end(2));
            if (openBrace < 0) {
                continue;
            }
            int closeBrace = findMatchingBrace(clean, openBrace);
            int declStartIdx = findDeclarationStart(clean, keywordIdx);
            int startLine = lineAt(lineStarts, declStartIdx);
            int endLine = lineAt(lineStarts, closeBrace >= 0 ? closeBrace : openBrace);
            String rawHeader = collapseWhitespace(raw.substring(declStartIdx, openBrace));
            List<String> annotations = extractAnnotations(rawHeader);
            int depth = braceDepthAt(clean, keywordIdx);

            String parentName = "";
            String qualifiedName = pkg.isEmpty() ? name : pkg + "." + name;
            for (int i = spans.size() - 1; i >= 0; i--) {
                TypeSpan prev = spans.get(i);
                if (prev.openBraceIdx < keywordIdx && keywordIdx < prev.closeBraceIdx) {
                    parentName = prev.symbol().name();
                    qualifiedName = prev.symbol().qualifiedName() + "." + name;
                    break;
                }
            }

            SourceSymbol sym = new SourceSymbol(
                    kind, name, qualifiedName, rawHeader, null, startLine, endLine, annotations, parentName);
            // Attach file in JavaSourceParser caller via copy if needed
            spans.add(new TypeSpan(sym, openBrace, closeBrace >= 0 ? closeBrace : clean.length() - 1, depth));
        }
        return spans;
    }

    private List<SourceSymbol> findCallablesInType(
            String clean,
            String raw,
            int[] lineStarts,
            TypeSpan owner) {
        List<SourceSymbol> callables = new ArrayList<>();
        int bodyStart = owner.openBraceIdx() + 1;
        int bodyEnd = owner.closeBraceIdx();
        if (bodyStart >= bodyEnd) {
            return callables;
        }
        int expectedDepth = owner.depth() + 1;

        Matcher m = CALLABLE_PATTERN.matcher(clean);
        m.region(bodyStart, bodyEnd);
        while (m.find()) {
            int nameStart = m.start(1);
            int depth = braceDepthAt(clean, nameStart);
            if (depth != expectedDepth) {
                continue;
            }
            String name = m.group(1);
            if (isControlKeyword(name)) {
                continue;
            }
            int declStart = findMemberDeclarationStart(clean, bodyStart, nameStart);
            String prefixBetween = clean.substring(declStart, nameStart).trim();
            // Reject method invocations / field assignments such as foo.bar(...) or x = bar(...)
            if (prefixBetween.contains("=") || prefixBetween.contains(".") || prefixBetween.contains("return")) {
                continue;
            }
            if (clean.charAt(Math.max(0, nameStart - 1)) == '.') {
                continue;
            }

            String delimiter = m.group(2);
            int delimIdx = m.start(2);
            int endIdx = delimIdx;
            if ("{".equals(delimiter)) {
                int matched = findMatchingBrace(clean, delimIdx);
                if (matched >= 0) {
                    endIdx = matched;
                }
            }
            int startLine = lineAt(lineStarts, declStart);
            int endLine = lineAt(lineStarts, endIdx);
            String sig = collapseWhitespace(raw.substring(declStart, delimIdx));
            List<String> annotations = extractAnnotations(sig);
            String kind = name.equals(owner.symbol().name()) ? "constructor" : "method";
            String qName = owner.symbol().qualifiedName() + "#" + name;
            callables.add(new SourceSymbol(
                    kind,
                    name,
                    qName,
                    sig,
                    null,
                    startLine,
                    endLine,
                    annotations,
                    owner.symbol().name()));
        }
        return callables;
    }

    public List<SourceSymbol> parseWithFilePath(Path file, String source) {
        List<SourceSymbol> raw = parseFile(file, source);
        List<SourceSymbol> withFile = new ArrayList<>(raw.size());
        for (SourceSymbol s : raw) {
            withFile.add(new SourceSymbol(
                    s.kind(),
                    s.name(),
                    s.qualifiedName(),
                    s.signature(),
                    file,
                    s.startLine(),
                    s.endLine(),
                    s.annotations(),
                    s.parentType()));
        }
        return withFile;
    }

    /**
     * Replaces comments, string literals, text blocks, and char literals with spaces,
     * preserving every {@code \n} so line numbers and brace positions stay exact.
     */
    public static String stripCommentsAndStrings(String source) {
        int n = source.length();
        char[] out = source.toCharArray();
        int i = 0;
        while (i < n) {
            char c = source.charAt(i);
            char next = (i + 1 < n) ? source.charAt(i + 1) : '\0';

            if (c == '/' && next == '/') {
                out[i] = ' ';
                out[i + 1] = ' ';
                i += 2;
                while (i < n && source.charAt(i) != '\n') {
                    out[i++] = ' ';
                }
            } else if (c == '/' && next == '*') {
                out[i] = ' ';
                out[i + 1] = ' ';
                i += 2;
                while (i < n) {
                    if (source.charAt(i) == '*' && i + 1 < n && source.charAt(i + 1) == '/') {
                        out[i] = ' ';
                        out[i + 1] = ' ';
                        i += 2;
                        break;
                    }
                    if (source.charAt(i) != '\n') {
                        out[i] = ' ';
                    }
                    i++;
                }
            } else if (c == '"' && i + 2 < n && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                // Java text block """ ... """
                out[i] = ' ';
                out[i + 1] = ' ';
                out[i + 2] = ' ';
                i += 3;
                while (i < n) {
                    if (source.charAt(i) == '\\' && i + 1 < n) {
                        out[i] = ' ';
                        if (source.charAt(i + 1) != '\n') {
                            out[i + 1] = ' ';
                        }
                        i += 2;
                        continue;
                    }
                    if (source.charAt(i) == '"' && i + 2 < n
                            && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                        out[i] = ' ';
                        out[i + 1] = ' ';
                        out[i + 2] = ' ';
                        i += 3;
                        break;
                    }
                    if (source.charAt(i) != '\n') {
                        out[i] = ' ';
                    }
                    i++;
                }
            } else if (c == '"') {
                out[i++] = ' ';
                while (i < n) {
                    char sc = source.charAt(i);
                    if (sc == '\\' && i + 1 < n) {
                        out[i] = ' ';
                        if (source.charAt(i + 1) != '\n') {
                            out[i + 1] = ' ';
                        }
                        i += 2;
                        continue;
                    }
                    if (sc == '"') {
                        out[i++] = ' ';
                        break;
                    }
                    if (sc == '\n') {
                        break;
                    }
                    out[i++] = ' ';
                }
            } else if (c == '\'') {
                out[i++] = ' ';
                while (i < n) {
                    char sc = source.charAt(i);
                    if (sc == '\\' && i + 1 < n) {
                        out[i] = ' ';
                        if (source.charAt(i + 1) != '\n') {
                            out[i + 1] = ' ';
                        }
                        i += 2;
                        continue;
                    }
                    if (sc == '\'') {
                        out[i++] = ' ';
                        break;
                    }
                    if (sc == '\n') {
                        break;
                    }
                    out[i++] = ' ';
                }
            } else {
                i++;
            }
        }
        return new String(out);
    }

    private static int findTypeBodyOpenBrace(String clean, int fromIdx) {
        int parenDepth = 0;
        for (int i = fromIdx; i < clean.length(); i++) {
            char c = clean.charAt(i);
            if (c == '(') {
                parenDepth++;
            } else if (c == ')') {
                parenDepth = Math.max(0, parenDepth - 1);
            } else if (c == '{' && parenDepth == 0) {
                return i;
            } else if (c == ';' && parenDepth == 0) {
                return -1;
            }
        }
        return -1;
    }

    private static int findMatchingBrace(String clean, int openBraceIdx) {
        int depth = 0;
        for (int i = openBraceIdx; i < clean.length(); i++) {
            char c = clean.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int findDeclarationStart(String clean, int keywordIdx) {
        int idx = keywordIdx - 1;
        while (idx >= 0) {
            char c = clean.charAt(idx);
            if (c == ';' || c == '{' || c == '}') {
                idx++;
                break;
            }
            idx--;
        }
        idx = Math.max(0, idx);
        while (idx < keywordIdx && Character.isWhitespace(clean.charAt(idx))) {
            idx++;
        }
        return idx;
    }

    private static int findMemberDeclarationStart(String clean, int bodyStart, int nameStart) {
        int idx = nameStart - 1;
        int parenDepth = 0;
        while (idx >= bodyStart) {
            char c = clean.charAt(idx);
            if (c == ')') {
                parenDepth++;
            } else if (c == '(') {
                parenDepth = Math.max(0, parenDepth - 1);
            } else if (parenDepth == 0 && (c == ';' || c == '{' || c == '}')) {
                idx++;
                break;
            }
            idx--;
        }
        idx = Math.max(bodyStart, idx);
        while (idx < nameStart && Character.isWhitespace(clean.charAt(idx))) {
            idx++;
        }
        return idx;
    }

    private static boolean isInsideParentheses(String clean, int pos) {
        int parenDepth = 0;
        for (int i = Math.max(0, pos - 200); i < pos; i++) {
            char c = clean.charAt(i);
            if (c == '(') {
                parenDepth++;
            } else if (c == ')') {
                parenDepth = Math.max(0, parenDepth - 1);
            } else if (c == ';' || c == '{' || c == '}') {
                parenDepth = 0;
            }
        }
        return parenDepth > 0;
    }

    private static int braceDepthAt(String clean, int pos) {
        int depth = 0;
        for (int i = 0; i < pos; i++) {
            char c = clean.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth = Math.max(0, depth - 1);
            }
        }
        return depth;
    }

    private static boolean isControlKeyword(String name) {
        return switch (name) {
            case "if", "for", "while", "switch", "catch", "synchronized", "try", "assert", "return", "throw", "new" -> true;
            default -> false;
        };
    }

    private static List<String> extractAnnotations(String header) {
        List<String> result = new ArrayList<>();
        Matcher m = Pattern.compile("@([A-Za-z_][A-Za-z0-9_.]*)").matcher(header);
        while (m.find()) {
            result.add("@" + m.group(1));
        }
        return result;
    }

    private static String collapseWhitespace(String text) {
        return text.trim().replaceAll("\\s+", " ");
    }

    private static int[] computeLineStarts(String text) {
        List<Integer> starts = new ArrayList<>();
        starts.add(0);
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                starts.add(i + 1);
            }
        }
        int[] arr = new int[starts.size()];
        for (int i = 0; i < starts.size(); i++) {
            arr[i] = starts.get(i);
        }
        return arr;
    }

    private static int lineAt(int[] lineStarts, int index) {
        int lo = 0;
        int hi = lineStarts.length - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (lineStarts[mid] <= index) {
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return hi + 1;
    }
}
