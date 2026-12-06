package com.andare.agent;

import com.andare.lang.LanguagePack;
import com.andare.lang.ProjectStructure;
import com.andare.model.ChatMessage;
import com.andare.tools.UndoHistory;
import com.andare.tools.WorkspaceGuard;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Holds workspace state, pinned context (files, log briefs), recent turns, and undo history.
 */
public final class SessionContext {

    private static final int MAX_RECENT_TURNS = 12;

    private final WorkspaceGuard guard;
    private final LanguagePack languagePack;
    private final UndoHistory undoHistory;
    private final Map<String, String> pinnedContext = new LinkedHashMap<>();
    private final Deque<ChatMessage> recentTurns = new ArrayDeque<>();
    private ProjectStructure cachedStructure;
    private String lastFocusedTarget = "";

    public SessionContext(WorkspaceGuard guard, LanguagePack languagePack, UndoHistory undoHistory) {
        this.guard = guard;
        this.languagePack = languagePack;
        this.undoHistory = undoHistory;
    }

    public WorkspaceGuard guard() {
        return guard;
    }

    public LanguagePack languagePack() {
        return languagePack;
    }

    public UndoHistory undoHistory() {
        return undoHistory;
    }

    public synchronized ProjectStructure structure() throws IOException {
        if (cachedStructure == null) {
            cachedStructure = languagePack.analyzeProject(guard.root());
        }
        return cachedStructure;
    }

    public synchronized void invalidateStructure() {
        cachedStructure = null;
    }

    public synchronized void pin(String label, String content) {
        pinnedContext.put(label, content);
    }

    public synchronized void clearPinned() {
        pinnedContext.clear();
    }

    public synchronized Map<String, String> pinnedSnapshot() {
        return new LinkedHashMap<>(pinnedContext);
    }

    public synchronized String lastFocusedTarget() {
        return lastFocusedTarget;
    }

    public synchronized void setLastFocusedTarget(String target) {
        this.lastFocusedTarget = target == null ? "" : target.trim();
    }

    public synchronized void addTurn(ChatMessage.Role role, String content) {
        if (content == null || content.isBlank()) {
            return;
        }
        recentTurns.addLast(ChatMessage.of(role, content));
        while (recentTurns.size() > MAX_RECENT_TURNS) {
            recentTurns.removeFirst();
        }
    }

    public synchronized List<ChatMessage> recentTurns() {
        return List.copyOf(recentTurns);
    }

    public synchronized void clearHistory() {
        recentTurns.clear();
        pinnedContext.clear();
        lastFocusedTarget = "";
    }

    public synchronized String formatPinnedBrief(int maxChars) {
        if (pinnedContext.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : pinnedContext.entrySet()) {
            sb.append("=== ").append(entry.getKey()).append(" ===\n");
            sb.append(entry.getValue().trim()).append("\n\n");
            if (maxChars > 0 && sb.length() >= maxChars) {
                break;
            }
        }
        String out = sb.toString().trim();
        if (maxChars > 0 && out.length() > maxChars) {
            return out.substring(0, Math.max(0, maxChars - 20)) + "\n...(truncated)";
        }
        return out;
    }
}
