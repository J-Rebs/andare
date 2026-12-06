package com.andare.model;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * JSON-schema descriptor for a tool exposed to a tool-capable {@link ModelClient}.
 */
public record ToolDefinition(String name, String description, JsonObject parametersSchema) {

    public ToolDefinition {
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(description, "description must not be null");
        Objects.requireNonNull(parametersSchema, "parametersSchema must not be null");
    }

    public static ToolDefinition stringSchema(
            String name,
            String description,
            Map<String, String> parameterDescriptions,
            List<String> requiredParameters) {
        JsonObject props = new JsonObject();
        if (parameterDescriptions != null) {
            for (Map.Entry<String, String> entry : parameterDescriptions.entrySet()) {
                JsonObject p = new JsonObject();
                p.addProperty("type", "string");
                p.addProperty("description", entry.getValue());
                props.add(entry.getKey(), p);
            }
        }
        JsonArray req = new JsonArray();
        if (requiredParameters != null) {
            for (String r : requiredParameters) {
                req.add(r);
            }
        }
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", props);
        schema.add("required", req);
        return new ToolDefinition(name, description, schema);
    }

    public JsonObject toOllamaToolJson() {
        JsonObject fn = new JsonObject();
        fn.addProperty("name", name);
        fn.addProperty("description", description);
        fn.add("parameters", parametersSchema);

        JsonObject wrapper = new JsonObject();
        wrapper.addProperty("type", "function");
        wrapper.add("function", fn);
        return wrapper;
    }
}
