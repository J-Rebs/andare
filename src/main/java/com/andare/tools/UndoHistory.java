package com.andare.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;

/**
 * In-memory undo stack for file edits applied by {@link EditFileTool}.
 */
public final class UndoHistory {

    public record Snapshot(Path file, boolean existedBefore, String previousContent, String summary) {}

    private final Deque<Snapshot> stack = new ArrayDeque<>();

    public synchronized void record(Path file, boolean existedBefore, String previousContent, String summary) {
        stack.push(new Snapshot(file, existedBefore, previousContent, summary));
    }

    public synchronized int size() {
        return stack.size();
    }

    public synchronized Optional<String> undoLast(WorkspaceGuard guard) throws IOException {
        if (stack.isEmpty()) {
            return Optional.empty();
        }
        Snapshot snap = stack.pop();
        if (!snap.existedBefore()) {
            Files.deleteIfExists(snap.file());
            return Optional.of("Deleted newly created file " + guard.relativize(snap.file()));
        }
        if (snap.file().getParent() != null) {
            Files.createDirectories(snap.file().getParent());
        }
        Files.writeString(snap.file(), snap.previousContent(), StandardCharsets.UTF_8);
        return Optional.of("Restored " + guard.relativize(snap.file()) + " (" + snap.summary() + ")");
    }
}
