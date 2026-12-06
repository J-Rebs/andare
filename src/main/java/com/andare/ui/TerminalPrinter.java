package com.andare.ui;

import java.io.PrintWriter;

/**
 * Clean terminal formatting helpers supporting both colorized TTY output and
 * plain-text pipe output ({@code --no-color} or non-TTY).
 */
public final class TerminalPrinter {

    private static final String RESET = "\u001B[0m";
    private static final String BOLD = "\u001B[1m";
    private static final String DIM = "\u001B[2m";
    private static final String CYAN = "\u001B[36m";
    private static final String GREEN = "\u001B[32m";
    private static final String YELLOW = "\u001B[33m";
    private static final String RED = "\u001B[31m";

    private final PrintWriter out;
    private final boolean color;

    public TerminalPrinter(PrintWriter out, boolean color) {
        this.out = out;
        this.color = color;
    }

    public boolean isColor() {
        return color;
    }

    public PrintWriter writer() {
        return out;
    }

    public void println(String text) {
        out.println(text);
        out.flush();
    }

    public void header(String title) {
        println(color ? BOLD + CYAN + title + RESET : title);
    }

    public void info(String text) {
        println(color ? DIM + text + RESET : text);
    }

    public void success(String text) {
        println(color ? GREEN + text + RESET : text);
    }

    public void warn(String text) {
        println(color ? YELLOW + text + RESET : text);
    }

    public void error(String text) {
        println(color ? RED + text + RESET : text);
    }

    public void phaseBanner(String phase, String modelName) {
        String line = "[" + phase + "] " + modelName;
        println(color ? BOLD + CYAN + line + RESET : line);
    }
}
