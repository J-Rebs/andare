package com.andare.tools;

import com.andare.model.ToolDefinition;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Allows the Planner/Coder model to ask the user a clarifying question when a
 * requirement, target class, or file placement is ambiguous instead of guessing.
 */
public final class AskUserTool implements Tool {

    @FunctionalInterface
    public interface QuestionPrompt {
        String ask(String question, String options) throws IOException;
    }

    private final QuestionPrompt prompt;

    public AskUserTool(QuestionPrompt prompt) {
        this.prompt = Objects.requireNonNull(prompt, "prompt must not be null");
    }

    @Override
    public String name() {
        return "ask_user";
    }

    @Override
    public String description() {
        return "Ask the user a brief clarifying question when requirements, target files, or design choices are unclear.";
    }

    @Override
    public String scopeAndLimits() {
        return "Read-only interactive prompt; reads one line from the user and returns their answer.";
    }

    @Override
    public ToolDefinition definition() {
        return ToolDefinition.stringSchema(
                name(),
                description(),
                Map.of(
                        "question", "Clear, specific question to ask the user",
                        "options", "Optional comma-separated choices (e.g. 'ToolRegistry, ChatCli')"),
                List.of("question"));
    }

    @Override
    public String describeAction(Map<String, String> arguments) {
        return "Ask user: " + (arguments == null ? "" : arguments.getOrDefault("question", ""));
    }

    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        String question = arguments == null ? "" : arguments.getOrDefault("question", "").trim();
        if (question.isEmpty()) {
            throw new IOException("Parameter 'question' must not be blank.");
        }
        String options = arguments == null ? "" : arguments.getOrDefault("options", "").trim();
        String answer = prompt.ask(question, options);
        if (answer == null || answer.isBlank()) {
            return "User gave no answer (proceed with best judgment or ask again).";
        }
        return "User answered: " + answer.trim();
    }
}
