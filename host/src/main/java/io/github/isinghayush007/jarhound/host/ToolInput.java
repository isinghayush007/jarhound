package io.github.isinghayush007.jarhound.host;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import java.util.Map;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Parses and validates a tool call's JSON arguments against the tool's input schema. */
final class ToolInput {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final JsonSchemaValidator VALIDATOR = McpJsonDefaults.getSchemaValidator();

    record Parsed(Map<String, Object> arguments, String error) {
    }

    static Parsed parse(String arguments, Tool tool) {
        Map<String, Object> parsed;
        try {
            parsed = parseArguments(arguments);
        } catch (IllegalArgumentException e) {
            return new Parsed(null, e.getMessage());
        }
        String validationError = validate(tool, parsed);
        return validationError == null
                ? new Parsed(parsed, null)
                : new Parsed(null, validationError);
    }

    private static Map<String, Object> parseArguments(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return Map.of();
        }
        JsonNode root;
        try {
            root = JSON.readTree(arguments);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "arguments are not valid JSON: " + LlmErrors.oneLine(e.getMessage()));
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("arguments must be a JSON object.");
        }
        try {
            return JSON.treeToValue(root, new TypeReference<Map<String, Object>>() {});
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("arguments could not be read: " + LlmErrors.oneLine(e.getMessage()));
        }
    }

    private static String validate(Tool tool, Map<String, Object> arguments) {
        Map<String, Object> schema = tool.inputSchema() == null ? Map.of("type", "object") : tool.inputSchema();
        try {
            JsonSchemaValidator.ValidationResponse response = VALIDATOR.validate(schema, arguments);
            if (response == null || response.valid()) {
                return null;
            }
            String message = response.errorMessage();
            if (message == null || message.isBlank()) {
                return "arguments do not match the tool's input schema";
            }
            return "arguments do not match the tool's input schema: " + LlmErrors.oneLine(message);
        } catch (RuntimeException e) {
            return "arguments could not be validated: " + LlmErrors.oneLine(e.getMessage());
        }
    }
}
