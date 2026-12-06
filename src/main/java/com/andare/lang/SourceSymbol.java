package com.andare.lang;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * A parsed structural symbol (type, method, constructor, function, etc.) in a workspace file.
 */
public record SourceSymbol(
        String kind,
        String name,
        String qualifiedName,
        String signature,
        Path file,
        int startLine,
        int endLine,
        List<String> annotations,
        String parentType) {

    public SourceSymbol {
        Objects.requireNonNull(kind, "kind must not be null");
        Objects.requireNonNull(name, "name must not be null");
        qualifiedName = qualifiedName == null ? name : qualifiedName;
        signature = signature == null ? name : signature;
        annotations = annotations == null ? List.of() : List.copyOf(annotations);
        parentType = parentType == null ? "" : parentType;
    }

    public boolean isType() {
        return "class".equals(kind)
                || "interface".equals(kind)
                || "record".equals(kind)
                || "enum".equals(kind)
                || "annotation".equals(kind);
    }

    public boolean isCallable() {
        return "method".equals(kind) || "constructor".equals(kind) || "function".equals(kind);
    }

    public int lineSpan() {
        return Math.max(1, endLine - startLine + 1);
    }
}
