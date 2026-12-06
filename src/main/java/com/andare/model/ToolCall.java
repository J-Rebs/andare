package com.andare.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A structured tool invocation requested by a tool-capable local model.
 */
public record ToolCall(String name, Map<String, String> arguments) {

    public ToolCall {
        Objects.requireNonNull(name, "name must not be null");
        arguments = arguments == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(arguments));
    }

    public String arg(String key) {
        return arguments.getOrDefault(key, "");
    }
}
