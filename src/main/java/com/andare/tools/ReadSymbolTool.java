package com.andare.tools;

import com.andare.lang.LanguagePack;
import com.andare.lang.SourceSymbol;
import com.andare.model.ToolDefinition;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Finds a class, interface, record, enum, or {@code Class#method} across the
 * workspace using the active {@link LanguagePack} and returns exact line-numbered source.
 */
public final class ReadSymbolTool implements Tool {

    private static final int MAX_CHARS = 4500;

    private final WorkspaceGuard guard;
    private final LanguagePack languagePack;

    public ReadSymbolTool(WorkspaceGuard guard, LanguagePack languagePack) {
        this.guard = guard;
        this.languagePack = languagePack;
    }

    @Override
    public String name() {
        return "read_symbol";
    }

    @Override
    public String description() {
        return "Read a Java class, record, interface, enum, or method by name (e.g. 'Main' or 'ChatCli#handleUserMessage').";
    }

    @Override
    public String scopeAndLimits() {
        return "Read-only symbol lookup inside workspace (capped at " + MAX_CHARS + " chars per symbol).";
    }

    @Override
    public ToolDefinition definition() {
        return ToolDefinition.stringSchema(
                name(),
                description(),
                Map.of("symbol", "Type name (e.g. 'OllamaModelClient') or Type#method (e.g. 'OllamaModelClient#chat')"),
                List.of("symbol"));
    }

    @Override
    public String describeAction(Map<String, String> arguments) {
        return "Read symbol '" + (arguments == null ? "" : arguments.getOrDefault("symbol", "")) + "'";
    }

    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        String target = arguments == null ? "" : arguments.getOrDefault("symbol", "").trim();
        if (target.isEmpty()) {
            throw new IOException("Parameter 'symbol' is required.");
        }
        String typePart = target;
        String memberPart = "";
        int hash = target.indexOf('#');
        if (hash >= 0) {
            typePart = target.substring(0, hash).trim();
            memberPart = target.substring(hash + 1).trim();
        }

        List<SourceSymbol> matches = findMatchingSymbols(typePart, memberPart);
        if (matches.isEmpty()) {
            return "Symbol not found in workspace: " + target;
        }

        SourceSymbol primary = matches.get(0);
        String fileContent = Files.readString(primary.file(), StandardCharsets.UTF_8);
        List<String> lines = List.of(fileContent.replace("\r\n", "\n").split("\n", -1));

        StringBuilder sb = new StringBuilder();
        sb.append("File: ").append(guard.relativize(primary.file()))
                .append(" (L").append(primary.startLine()).append("-").append(primary.endLine()).append(")\n");
        sb.append("Symbol: ").append(primary.kind()).append(' ').append(primary.qualifiedName()).append('\n');
        if (matches.size() > 1) {
            sb.append("Other matches (").append(matches.size() - 1).append("): ");
            for (int i = 1; i < Math.min(5, matches.size()); i++) {
                SourceSymbol extra = matches.get(i);
                if (i > 1) {
                    sb.append(", ");
                }
                sb.append(guard.relativize(extra.file())).append(":L").append(extra.startLine());
            }
            sb.append('\n');
        }
        sb.append('\n');

        int start = Math.max(1, primary.startLine());
        int end = Math.min(lines.size(), primary.endLine());
        boolean truncated = false;
        for (int ln = start; ln <= end; ln++) {
            String row = String.format("%4d | %s\n", ln, lines.get(ln - 1));
            if (sb.length() + row.length() > MAX_CHARS) {
                sb.append("... (truncated at ").append(MAX_CHARS)
                        .append(" chars; use read_file with start_line=").append(ln).append(" to continue)\n");
                truncated = true;
                break;
            }
            sb.append(row);
        }
        if (truncated && primary.isType()) {
            List<SourceSymbol> fileSymbols = languagePack.parseFile(primary.file(), fileContent);
            List<String> methodOutline = new ArrayList<>();
            for (SourceSymbol sym : fileSymbols) {
                if (sym.isCallable()
                        && sym.parentType().equals(primary.name())
                        && methodOutline.size() < 25) {
                    methodOutline.add(sym.name() + " (L" + sym.startLine() + "-" + sym.endLine() + ")");
                }
            }
            if (!methodOutline.isEmpty()) {
                sb.append("Methods in ").append(primary.name()).append(": ")
                        .append(String.join(", ", methodOutline)).append('\n');
            }
        }
        return sb.toString();
    }

    public List<SourceSymbol> findMatchingSymbols(String typePart, String memberPart) throws IOException {
        List<SourceSymbol> exact = new ArrayList<>();
        List<SourceSymbol> partial = new ArrayList<>();

        try (var stream = Files.walk(guard.root(), 12)) {
            List<Path> files = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> !WorkspaceGuard.isInsideIgnoredDir(guard.root().relativize(p)))
                    .filter(p -> matchesLanguageExtension(p))
                    .toList();

            for (Path file : files) {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                List<SourceSymbol> symbols = languagePack.parseFile(file, content);
                for (SourceSymbol sym : symbols) {
                    if (!memberPart.isEmpty()) {
                        boolean typeMatch = typePart.isEmpty()
                                || sym.parentType().equalsIgnoreCase(typePart)
                                || sym.qualifiedName().toLowerCase().contains(typePart.toLowerCase() + "#");
                        if (typeMatch && sym.isCallable() && sym.name().equalsIgnoreCase(memberPart)) {
                            exact.add(sym);
                        }
                    } else {
                        if (sym.name().equalsIgnoreCase(typePart) || sym.qualifiedName().equalsIgnoreCase(typePart)) {
                            exact.add(sym);
                        } else if (sym.qualifiedName().toLowerCase().endsWith("." + typePart.toLowerCase())) {
                            partial.add(sym);
                        }
                    }
                }
            }
        }
        return !exact.isEmpty() ? exact : partial;
    }

    private boolean matchesLanguageExtension(Path p) {
        String name = p.getFileName().toString().toLowerCase();
        for (String ext : languagePack.fileExtensions()) {
            if (name.endsWith(ext.toLowerCase())) {
                return true;
            }
        }
        return false;
    }
}
