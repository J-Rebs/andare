package com.andare.tools;

/**
 * Callback for asking the user {@code [y/N]} approval before executing a
 * write, build/test, or shell tool.
 */
@FunctionalInterface
public interface ApprovalPrompt {
    boolean approve(String title, String details, String safetyWarning);
}
