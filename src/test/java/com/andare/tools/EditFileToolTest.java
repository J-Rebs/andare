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
}
