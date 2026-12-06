package com.andare.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EditFileToolTest {

    @Test
    void previewsDiffAppliesOnApprovalAndSupportsUndo(@TempDir Path root) throws IOException {
        Path file = root.resolve("App.java");
        Files.writeString(file, "public class App {\n  int a = 1;\n}\n");

        WorkspaceGuard guard = new WorkspaceGuard(root);
        UndoHistory undo = new UndoHistory();
        AtomicReference<String> previewSeen = new AtomicReference<>("");

        EditFileTool tool = new EditFileTool(guard, undo, (title, details, warn) -> {
            previewSeen.set(details);
            return true;
        }, false);

        String result = tool.applyDirect("App.java", "  int a = 1;", "  int a = 42;", false);
        assertTrue(result.startsWith("Applied edit"));
        assertTrue(previewSeen.get().contains("-  int a = 1;"));
        assertTrue(previewSeen.get().contains("+  int a = 42;"));
        assertTrue(Files.readString(file).contains("int a = 42;"));

        String undone = undo.undoLast(guard).orElseThrow();
        assertTrue(undone.contains("Restored App.java"));
        assertTrue(Files.readString(file).contains("int a = 1;"));
    }

    @Test
    void leavesFileUntouchedWhenDeclinedAndBlocksTraversal(@TempDir Path root) throws IOException {
        Path file = root.resolve("App.java");
        Files.writeString(file, "int x = 1;\n");

        WorkspaceGuard guard = new WorkspaceGuard(root);
        UndoHistory undo = new UndoHistory();
        EditFileTool declineTool = new EditFileTool(guard, undo, (t, d, w) -> false, false);

        String out = declineTool.applyDirect("App.java", "int x = 1;", "int x = 9;", false);
        assertTrue(out.contains("declined"));
        assertEquals("int x = 1;\n", Files.readString(file));
        assertEquals(0, undo.size());

        assertThrows(IOException.class, () -> declineTool.applyDirect("../escape.txt", "", "bad", true));
        assertFalse(Files.exists(root.getParent().resolve("escape.txt")));
    }

    @Test
    void rejectsAmbiguousSearchMatch(@TempDir Path root) throws IOException {
        Path file = root.resolve("Dup.java");
        Files.writeString(file, "return 0;\nreturn 0;\n");

        EditFileTool tool = new EditFileTool(new WorkspaceGuard(root), new UndoHistory(), (t, d, w) -> true, false);
        IOException ex = assertThrows(IOException.class,
                () -> tool.applyDirect("Dup.java", "return 0;", "return 1;", false));
        assertTrue(ex.getMessage().contains("Ambiguous"));
    }

    @Test
    void fuzzyResolvesReplaceToSrcAndBlocksShadowNewFileOutsideSrc(@TempDir Path root) throws IOException {
        Path srcFile = root.resolve("src/main/java/com/acme/Router.java");
        Files.createDirectories(srcFile.getParent());
        Files.writeString(srcFile, "package com.acme;\npublic class Router {\n    int mode() { return 1; }\n}\n");

        WorkspaceGuard guard = new WorkspaceGuard(root);
        EditFileTool tool = new EditFileTool(guard, new UndoHistory(), (t, d, w) -> true, false);

        // Creating a shadow file outside src/ must be blocked with a clear hint
        IOException shadowEx = assertThrows(IOException.class,
                () -> tool.applyDirect("com/acme/Router.java", "", "class Router {}", true));
        assertTrue(shadowEx.getMessage().contains("Refusing to create duplicate file"));
        assertTrue(shadowEx.getMessage().contains("src/main/java/com/acme/Router.java"));
        assertFalse(Files.exists(root.resolve("com/acme/Router.java")));

        // Editing with package-relative path resolves to the real src/main/java file
        String res = tool.applyDirect("com/acme/Router.java", "    int mode() { return 1; }",
                "    int mode() { return 2; }", false);
        assertTrue(res.contains("src/main/java/com/acme/Router.java"));
        assertTrue(Files.readString(srcFile).contains("return 2;"));

        // Editing with a dot-qualified class name (com.acme.Router) also resolves cleanly
        String dotRes = tool.applyDirect("com.acme.Router", "    int mode() { return 2; }",
                "    int mode() { return 3; }", false);
        assertTrue(dotRes.contains("src/main/java/com/acme/Router.java"));
        assertTrue(Files.readString(srcFile).contains("return 3;"));
    }
}
