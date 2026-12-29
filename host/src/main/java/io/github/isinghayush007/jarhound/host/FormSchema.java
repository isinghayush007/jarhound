package io.github.isinghayush007.jarhound.host;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads a form schema, describes its fields, checks one entry and checks the whole answer. */
final class FormSchema {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final JsonSchemaValidator VALIDATOR = McpJsonDefaults.getSchemaValidator();
    private static final List<String> TYPES = List.of("string", "integer", "number", "boolean");

    enum Kind { TEXT, INTEGER, NUMBER, BOOLEAN, ONE_CHOICE, SEVERAL_CHOICES }

    record Choice(Object value, String label) {}

    record Field(
            String name, JsonNode schema, Map<String, Object> schemaMap, String title, String description,
            boolean required, Kind kind, String valueType, List<Choice> choices, Object defaultValue,
            boolean hasDefault) {}

    static final class UnsupportedForm extends RuntimeException {
        UnsupportedForm(String message) { super(message); }
    }
    static final class WrongEntry extends RuntimeException {
        WrongEntry(String message) { super(message); }
    }
    private final List<Field> fields;

    private FormSchema(List<Field> fields) {
        this.fields = List.copyOf(fields);
    }

    List<Field> fields() {
        return fields;
    }

    static FormSchema parse(Map<String, Object> requestedSchema) {
        Map<String, Object> schema = requestedSchema == null ? Map.of() : requestedSchema;
        JsonSchemaValidator.ValidationResponse schemaCheck = VALIDATOR.validateSchema(schema);
        if (schemaCheck != null && !schemaCheck.valid()) {
            throw new UnsupportedForm("the form schema is not valid");
        }
        JsonNode root = JSON.valueToTree(schema);
        if (!root.isObject() || !root.path("type").isString() || !"object".equals(root.path("type").stringValue())) {
            throw new UnsupportedForm("the form is not an object");
        }
        JsonNode properties = root.path("properties");
        if (!properties.isObject()) {
            throw new UnsupportedForm("the form has no fields");
        }
        Set<String> required = new LinkedHashSet<>();
        JsonNode requiredNode = root.path("required");
        if (requiredNode.isArray()) {
            for (JsonNode item : requiredNode.values()) {
                if (!item.isString()) {
                    throw new UnsupportedForm("required must list field names");
                }
                required.add(item.stringValue());
            }
        } else if (!requiredNode.isMissingNode() && !requiredNode.isNull()) {
            throw new UnsupportedForm("required must be a list");
        }
        List<Field> parsed = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        for (Map.Entry<String, JsonNode> entry : properties.properties()) {
            names.add(entry.getKey());
            parsed.add(parseField(entry.getKey(), entry.getValue(), required.contains(entry.getKey())));
        }
        for (String name : required) {
            if (!names.contains(name)) {
                throw new UnsupportedForm("required field \"" + name + "\" is not in the form");
            }
        }
        return new FormSchema(parsed);
    }

    private static Field parseField(String name, JsonNode schema, boolean required) {
        if (schema == null || !schema.isObject() || !schema.path("type").isString()) {
            throw new UnsupportedForm("field \"" + name + "\" has no supported type");
        }
        String type = schema.path("type").stringValue();
        String title = text(schema, "title", name);
        String description = text(schema, "description", "");
        Kind kind;
        String valueType = type;
        List<Choice> choices = List.of();
        if ("array".equals(type)) {
            JsonNode items = schema.path("items");
            if (!items.isObject() || !items.path("type").isString()
                    || !TYPES.contains(items.path("type").stringValue())) {
                throw new UnsupportedForm("field \"" + name + "\" has a nested or unknown item type");
            }
            valueType = items.path("type").stringValue();
            choices = parseChoices(items, valueType, name)
                    .orElseThrow(() -> new UnsupportedForm("field \"" + name + "\" is an array without choices"));
            kind = Kind.SEVERAL_CHOICES;
        } else if (!TYPES.contains(type)) {
            throw new UnsupportedForm("field \"" + name + "\" has an unsupported type \"" + type + "\"");
        } else {
            Optional<List<Choice>> fieldChoices = parseChoices(schema, type, name);
            if (fieldChoices.isPresent()) {
                kind = Kind.ONE_CHOICE;
                choices = fieldChoices.get();
            } else {
                kind = switch (type) {
                    case "string" -> Kind.TEXT;
                    case "integer" -> Kind.INTEGER;
                    case "number" -> Kind.NUMBER;
                    default -> Kind.BOOLEAN;
                };
            }
        }
        String pattern = text(schema, "pattern", null);
        if (pattern != null) {
            try {
                Pattern.compile(pattern);
            } catch (PatternSyntaxException e) {
                throw new UnsupportedForm("field \"" + name + "\" has an invalid pattern");
            }
        }
        JsonNode defaultNode = schema.path("default");
        boolean hasDefault = !defaultNode.isMissingNode() && !defaultNode.isNull();
        Map<String, Object> schemaMap = JSON.convertValue(schema, new TypeReference<Map<String, Object>>() {});
        Object defaultValue = hasDefault ? parseDefault(name, kind, valueType, choices, defaultNode) : null;
        if (hasDefault) {
            if (defaultValue instanceof String textValue) {
                checkFormat(name, schema, textValue);
            }
            String problem = valueError(schemaMap, name, defaultValue);
            if (problem != null) {
                throw new UnsupportedForm("field \"" + name + "\" has an invalid default: " + problem);
            }
        }
        return new Field(name, schema, schemaMap, title, description, required, kind, valueType,
                List.copyOf(choices), defaultValue, hasDefault);
    }

    private static Optional<List<Choice>> parseChoices(JsonNode schema, String type, String fieldName) {
        JsonNode oneOf = schema.path("oneOf");
        JsonNode enumNode = schema.path("enum");
        if (!oneOf.isMissingNode() && !oneOf.isNull()) {
            if (!oneOf.isArray() || oneOf.isEmpty()) {
                throw new UnsupportedForm("field \"" + fieldName + "\" has an invalid oneOf");
            }
            List<Choice> choices = new ArrayList<>();
            for (JsonNode option : oneOf.values()) {
                if (!option.isObject() || option.path("const").isMissingNode() || option.path("const").isNull()) {
                    throw new UnsupportedForm("field \"" + fieldName + "\" has a choice without const");
                }
                Object value = choiceValue(option.path("const"), type, fieldName);
                String label = text(option, "title", label(option.path("const"), value));
                String description = text(option, "description", "");
                choices.add(new Choice(value, description.isBlank() ? label : label + " - " + description));
            }
            return Optional.of(choices);
        }
        if (!enumNode.isMissingNode() && !enumNode.isNull()) {
            if (!enumNode.isArray() || enumNode.isEmpty()) {
                throw new UnsupportedForm("field \"" + fieldName + "\" has an invalid enum");
            }
            List<Choice> choices = new ArrayList<>();
            for (JsonNode option : enumNode.values()) {
                Object value = choiceValue(option, type, fieldName);
                choices.add(new Choice(value, label(option, value)));
            }
            return Optional.of(choices);
        }
        return Optional.empty();
    }

    private static Object choiceValue(JsonNode node, String type, String fieldName) {
        if ("string".equals(type) && node.isString()) return node.stringValue();
        if ("integer".equals(type) && node.isIntegralNumber()) return node.longValue();
        if ("number".equals(type) && node.isNumber()) return node.doubleValue();
        if ("boolean".equals(type) && node.isBoolean()) return node.booleanValue();
        throw new UnsupportedForm("field \"" + fieldName + "\" has a choice that is not a " + type);
    }

    private static String label(JsonNode node, Object value) {
        if (node.isString()) return node.stringValue();
        return value instanceof Boolean flag ? (flag ? "yes" : "no") : node.toString();
    }

    private static Object parseDefault(
            String name, Kind kind, String valueType, List<Choice> choices, JsonNode node) {
        return switch (kind) {
            case TEXT -> {
                if (!node.isString()) throw new UnsupportedForm("field \"" + name + "\" has a default that is not text");
                yield node.stringValue();
            }
            case INTEGER -> {
                if (!node.isIntegralNumber()) {
                    throw new UnsupportedForm("field \"" + name + "\" has a default that is not a whole number");
                }
                yield node.longValue();
            }
            case NUMBER -> {
                if (!node.isNumber()) throw new UnsupportedForm("field \"" + name + "\" has a default that is not a number");
                yield node.doubleValue();
            }
            case BOOLEAN -> {
                if (!node.isBoolean()) throw new UnsupportedForm("field \"" + name + "\" has a default that is not yes or no");
                yield node.booleanValue();
            }
            case ONE_CHOICE -> {
                Object value = choiceValue(node, valueType, name);
                if (choiceIndex(choices, value) < 0) {
                    throw new UnsupportedForm("field \"" + name + "\" has a default that is not a choice");
                }
                yield value;
            }
            case SEVERAL_CHOICES -> {
                if (!node.isArray()) throw new UnsupportedForm("field \"" + name + "\" has a default that is not a list");
                List<Object> values = new ArrayList<>();
                for (JsonNode item : node.values()) {
                    Object value = choiceValue(item, valueType, name);
                    if (choiceIndex(choices, value) < 0) {
                        throw new UnsupportedForm("field \"" + name + "\" has a default that is not a choice");
                    }
                    values.add(value);
                }
                yield values;
            }
        };
    }
    /** Parses and checks one non-blank entry for a field. */

    Object value(Field field, String input) {
        Object value = switch (field.kind()) {
            case TEXT -> input;
            case INTEGER -> {
                try {
                    yield Long.parseLong(input);
                } catch (NumberFormatException e) {
                    throw new WrongEntry("enter a whole number.");
                }
            }
            case NUMBER -> {
                try {
                    double number = new java.math.BigDecimal(input).doubleValue();
                    if (Double.isInfinite(number) || Double.isNaN(number)) {
                        throw new WrongEntry("enter a smaller number.");
                    }
                    yield number;
                } catch (NumberFormatException e) {
                    throw new WrongEntry("enter a number.");
                }
            }
            case BOOLEAN -> switch (input.toLowerCase(Locale.ROOT)) {
                case "y", "yes", "true" -> true;
                case "n", "no", "false" -> false;
                default -> throw new WrongEntry("enter yes or no.");
            };
            case ONE_CHOICE -> field.choices().get(parseChoiceIndex(input, field.choices().size())).value();
            case SEVERAL_CHOICES -> parseSeveralChoices(field, input);
        };
        if (value instanceof String textValue) {
            checkFormat(field.name(), field.schema(), textValue);
        }
        String problem = valueError(field.schemaMap(), field.name(), value);
        if (problem != null) throw new WrongEntry(problem);
        return value;
    }

    private static int parseChoiceIndex(String input, int count) {
        int index;
        try {
            index = Integer.parseInt(input);
        } catch (NumberFormatException e) {
            throw new WrongEntry("enter a number from 1 to " + count + ".");
        }
        if (index < 1 || index > count) throw new WrongEntry("enter a number from 1 to " + count + ".");
        return index - 1;
    }

    private static List<Object> parseSeveralChoices(Field field, String input) {
        String[] tokens = input.trim().split("\\s*[,\\s]+\\s*");
        if (tokens.length == 0 || (tokens.length == 1 && tokens[0].isEmpty())) {
            throw new WrongEntry("enter one or more choice numbers.");
        }
        Set<Integer> selected = new LinkedHashSet<>();
        for (String token : tokens) {
            int index = parseChoiceIndex(token, field.choices().size());
            if (!selected.add(index)) {
                throw new WrongEntry("choice " + (index + 1) + " was entered more than once.");
            }
        }
        List<Object> values = new ArrayList<>();
        for (int index : selected) values.add(field.choices().get(index).value());
        return values;
    }
    // Checks one value against its field schema using the SDK validator.

    private static String valueError(Map<String, Object> schemaMap, String name, Object value) {
        Map<String, Object> wrapper = Map.of(
                "type", "object", "properties", Map.of(name, schemaMap), "required", List.of(name));
        try {
            JsonSchemaValidator.ValidationResponse response = VALIDATOR.validate(wrapper, Map.of(name, value));
            return response == null || response.valid()
                    ? null
                    : clean(response.errorMessage(), name);
        } catch (RuntimeException e) {
            return "invalid entry.";
        }
    }

    static int choiceIndex(List<Choice> choices, Object value) {
        for (int i = 0; i < choices.size(); i++) {
            if (choices.get(i).value().equals(value)) return i;
        }
        return -1;
    }
    // The SDK validator checks structure and limits but not string formats by default.

    private static void checkFormat(String name, JsonNode schema, String value) {
        String format = text(schema, "format", null);
        if (format != null && !validFormat(format, value)) {
            throw new WrongEntry("must be a valid " + format + ".");
        }
    }

    private static boolean validFormat(String format, String value) {
        try {
            return switch (format) {
                case "email" -> value.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
                case "uri" -> validUri(value, true);
                case "uri-reference" -> validUri(value, false);
                case "date" -> { LocalDate.parse(value); yield true; }
                case "time" -> { LocalTime.parse(value); yield true; }
                case "date-time" -> { OffsetDateTime.parse(value); yield true; }
                case "uuid" -> { UUID.fromString(value); yield true; }
                case "ipv4" -> value.matches(
                        "^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
                case "hostname" -> value.length() <= 253 && value.matches(
                        "^(?=.{1,253}$)([A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$");
                default -> true;
            };
        } catch (DateTimeParseException | IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean validUri(String value, boolean requireScheme) {
        try {
            URI uri = new URI(value);
            return !requireScheme || uri.isAbsolute();
        } catch (URISyntaxException e) {
            return false;
        }
    }

    String validateWhole(Map<String, Object> requestedSchema, Map<String, Object> content) {
        try {
            JsonSchemaValidator.ValidationResponse response = VALIDATOR.validate(requestedSchema, content);
            return response == null || response.valid() ? null : clean(response.errorMessage(), null);
        } catch (RuntimeException e) {
            return "could not be validated";
        }
    }

    private static String clean(String message, String name) {
        if (message == null || message.isBlank()) return "does not match the schema.";
        String cleaned = message
                .replace("Validation failed: JSON schema validation errors: ", "")
                .replace("[", "").replace("]", "").trim();
        if (name != null) {
            cleaned = cleaned.replace("/" + name + ": ", "").replace("/" + name + ":", "");
            cleaned = cleaned.replaceAll("(?<=\\p{Alnum})(?=must )", ", ");
        }
        return LlmErrors.oneLine(cleaned).trim();
    }

    private static String text(JsonNode node, String key, String fallback) {
        JsonNode value = node == null ? null : node.path(key);
        return value != null && value.isString() && !value.stringValue().isBlank()
                ? value.stringValue() : fallback;
    }
}
