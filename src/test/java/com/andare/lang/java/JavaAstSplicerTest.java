package com.andare.lang.java;

import com.andare.lang.java.JavaAstSplicer.Operation;
import com.andare.lang.java.JavaAstSplicer.SpliceRequest;
import com.andare.lang.java.JavaAstSplicer.SpliceResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaAstSplicerTest {

    private final JavaAstSplicer splicer = new JavaAstSplicer();

    @Test
    void replacesOverloadedMethodByExactSourcePositionAndAddsMissingImport(@TempDir Path root) throws IOException {
        Path file = root.resolve("src/main/java/com/acme/ChatCli.java");
        Files.createDirectories(file.getParent());
        String existing = """
                package com.acme;

                import java.util.List;

                public class ChatCli {
                    public String format(String msg) {
                        return msg;
                    }

                    public String format(String msg, boolean upper) {
                        return msg;
                    }
                }
                """;
        Files.writeString(file, existing);

        SpliceRequest req = new SpliceRequest(
                Operation.REPLACE_SYMBOL,
                "format",
                0,
                0,
                List.of("java.util.Locale"),
                """
                public String format(String msg, boolean upper) {
                    return upper ? msg.toUpperCase(Locale.ROOT) : msg;
                }
                """);

        SpliceResult res = splicer.splice(
                root, file, "src/main/java/com/acme/ChatCli.java", true, existing, req);

        assertTrue(res.isSyntaxValid(), () -> "Unexpected syntax errors: " + res.syntaxErrors());
        assertTrue(res.splicedSource().contains("import java.util.Locale;"));
        assertTrue(res.splicedSource().contains("msg.toUpperCase(Locale.ROOT)"));
        // Single-arg overload must remain untouched
        assertTrue(res.splicedSource().contains("public String format(String msg) {\n        return msg;\n    }"));
    }

    @Test
    void insertsNewMemberBeforeClosingBraceAndHoistsStrayImports(@TempDir Path root) throws IOException {
        Path file = root.resolve("src/main/java/com/acme/ContextStore.java");
        Files.createDirectories(file.getParent());
        String existing = """
                package com.acme;

                public class ContextStore {
                    private int count = 3;

                    public int count() {
                        return count;
                    }
                }
                """;
        Files.writeString(file, existing);

        SpliceRequest req = new SpliceRequest(
                Operation.INSERT_MEMBER,
                "ContextStore",
                0,
                0,
                List.of(),
                """
                import java.time.Instant;
                public Instant clearAll() {
                    this.count = 0;
                    return Instant.now();
                }
                """);

        SpliceResult res = splicer.splice(
                root, file, "src/main/java/com/acme/ContextStore.java", true, existing, req);

        assertTrue(res.isSyntaxValid(), () -> "Unexpected syntax errors: " + res.syntaxErrors());
        assertTrue(res.splicedSource().contains("import java.time.Instant;"));
        assertTrue(res.splicedSource().contains("public Instant clearAll()"));
    }

    @Test
    void assemblesNewFileInfersPackageAndDetectsSyntaxErrorsInMemory(@TempDir Path root) throws IOException {
        Path newFile = root.resolve("src/main/java/com/acme/tools/ClearContextTool.java");

        SpliceRequest validReq = new SpliceRequest(
                Operation.NEW_FILE,
                "ClearContextTool",
                0,
                0,
                List.of("java.util.Map"),
                """
                public final class ClearContextTool {
                    public String execute(Map<String, String> args) {
                        return "Context cleared.";
                    }
                }
                """);
        SpliceResult validRes = splicer.splice(
                root, newFile, "src/main/java/com/acme/tools/ClearContextTool.java", false, "", validReq);

        assertTrue(validRes.isSyntaxValid());
        assertTrue(validRes.splicedSource().startsWith("package com.acme.tools;"));
        assertTrue(validRes.splicedSource().contains("import java.util.Map;"));

        SpliceRequest brokenReq = new SpliceRequest(
                Operation.NEW_FILE,
                "ClearContextTool",
                0,
                0,
                List.of(),
                "public final class ClearContextTool { public String broken( { return \"x\"; }");
        SpliceResult brokenRes = splicer.splice(
                root, newFile, "src/main/java/com/acme/tools/ClearContextTool.java", false, "", brokenReq);

        assertFalse(brokenRes.isSyntaxValid());
        assertFalse(brokenRes.syntaxErrors().isEmpty());
    }

    @Test
    void rejectsClassNameReplaceSymbolAndNestedDuplicateRecordDeclarations(@TempDir Path root) throws IOException {
        Path file = root.resolve("src/main/java/com/acme/ChatMessage.java");
        Files.createDirectories(file.getParent());
        String existing = """
                package com.acme;

                public record ChatMessage(String role, String content) {
                    public ChatMessage {
                        if (role == null) throw new IllegalArgumentException();
                    }
                }
                """;
        Files.writeString(file, existing);

        // 1. REPLACE_SYMBOL with class name must be rejected rather than appending duplicates
        SpliceRequest badReplace = new SpliceRequest(
                Operation.REPLACE_SYMBOL,
                "ChatMessage",
                0,
                0,
                List.of(),
                "public void clear() {}");
        SpliceResult badReplaceRes = splicer.splice(
                root, file, "src/main/java/com/acme/ChatMessage.java", true, existing, badReplace);
        assertFalse(badReplaceRes.isSyntaxValid());
        assertTrue(badReplaceRes.syntaxErrors().get(0).contains("not found"));

        // 2. INSERT_MEMBER redeclaring nested `record ChatMessage` must be rejected by AST duplicate-type gate
        SpliceRequest nestedDup = new SpliceRequest(
                Operation.INSERT_MEMBER,
                "ChatMessage",
                0,
                0,
                List.of(),
                "record ChatMessage(String role, String content) {}");
        SpliceResult nestedDupRes = splicer.splice(
                root, file, "src/main/java/com/acme/ChatMessage.java", true, existing, nestedDup);
        assertFalse(nestedDupRes.isSyntaxValid());
        assertTrue(nestedDupRes.syntaxErrors().get(0).contains("Duplicate type declaration"));
    }
}
