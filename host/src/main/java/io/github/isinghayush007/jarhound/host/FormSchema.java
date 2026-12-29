package io.github.isinghayush007.jarhound.host;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads a form schema, describes its fields, checks one entry and checks the whole answer. */
final class FormSchema {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final JsonSchemaValidator VALIDATOR = McpJsonDefaults.getSchemaValidator();
    private static final List<String> TYPES = List.of("string", "integer", "number", "boolean");
    private static final Set<String> FORMATS = Set.of("email", "uri", "date", "date-time");
    private static final Set<String> STRING_KEYS = Set.of("type", "title", "description", "default",
            "minLength", "maxLength", "format", "enum", "oneOf", "anyOf");
    private static final Set<String> NUMBER_KEYS = Set.of("type", "title", "description", "default", "minimum", "maximum");
    private static final Set<String> BOOLEAN_KEYS = Set.of("type", "title", "description", "default");
    private static final Set<String> ARRAY_KEYS =
            Set.of("type", "title", "description", "default", "items", "minItems", "maxItems");
    private static final Set<String> ITEM_KEYS = Set.of("type", "title", "description", "enum", "oneOf", "anyOf");

    enum Kind { TEXT, INTEGER, NUMBER, BOOLEAN, ONE_CHOICE, SEVERAL_CHOICES }
    record Choice(String value, String label) {}
    record Field(
            String name, JsonNode schema, Map<String, Object> schemaMap, String title, String description,
            boolean required, Kind kind, List<Choice> choices, Object defaultValue, boolean hasDefault) {}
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
                if (!item.isString()) throw new UnsupportedForm("required must list field names");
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

    // Checks the field uses only keywords in the restricted form subset and the allowed keys for its kind.
    private static Field parseField(String name, JsonNode schema, boolean required) {
        if (schema == null || !schema.isObject() || !schema.path("type").isString()) {
            throw new UnsupportedForm("field \"" + name + "\" has no supported type");
        }
        String type = schema.path("type").stringValue();
        String title = text(schema, "title", name);
        String description = text(schema, "description", "");
        Kind kind;
        List<Choice> choices = List.of();
        if ("array".equals(type)) {
            allowKeywords(name, schema, ARRAY_KEYS);
            JsonNode items = schema.path("items");
            if (!items.isObject()) throw new UnsupportedForm("field \"" + name + "\" is not a multi-select enum");
            allowKeywords(name, items, ITEM_KEYS);
            JsonNode itemType = items.path("type");
            if (!itemType.isMissingNode() && !itemType.isNull()
                    && (!itemType.isString() || !"string".equals(itemType.stringValue()))) {
                throw new UnsupportedForm("field \"" + name + "\" has choices that are not strings");
            }
            choices = parseChoices(items, name)
                    .orElseThrow(() -> new UnsupportedForm("field \"" + name + "\" is an array without choices"));
            kind = Kind.SEVERAL_CHOICES;
        } else if (!TYPES.contains(type)) {
            throw new UnsupportedForm("field \"" + name + "\" has an unsupported type \"" + type + "\"");
        } else if ("string".equals(type)) {
            allowKeywords(name, schema, STRING_KEYS);
            JsonNode formatNode = schema.path("format");
            if (!formatNode.isMissingNode() && !formatNode.isNull()
                    && (!formatNode.isString() || !FORMATS.contains(formatNode.stringValue()))) {
                throw new UnsupportedForm("field \"" + name + "\" has an unsupported format");
            }
            Optional<List<Choice>> fieldChoices = parseChoices(schema, name);
            if (fieldChoices.isPresent()) {
                kind = Kind.ONE_CHOICE;
                choices = fieldChoices.get();
            } else {
                kind = Kind.TEXT;
            }
        } else if ("integer".equals(type) || "number".equals(type)) {
            allowKeywords(name, schema, NUMBER_KEYS);
            kind = "integer".equals(type) ? Kind.INTEGER : Kind.NUMBER;
        } else {
            allowKeywords(name, schema, BOOLEAN_KEYS);
            kind = Kind.BOOLEAN;
        }
        JsonNode defaultNode = schema.path("default");
        boolean hasDefault = !defaultNode.isMissingNode() && !defaultNode.isNull();
        Map<String, Object> schemaMap = JSON.convertValue(schema, new TypeReference<Map<String, Object>>() {});
        Object defaultValue = hasDefault ? parseDefault(name, kind, choices, defaultNode) : null;
        if (hasDefault) {
            String formatProblem = defaultValue instanceof String textValue ? formatError(schema, textValue) : null;
            if (formatProblem != null) {
                throw new UnsupportedForm("field \"" + name + "\" has an invalid default: " + formatProblem);
            }
            String problem = valueError(schemaMap, name, defaultValue);
            if (problem != null) {
                throw new UnsupportedForm("field \"" + name + "\" has an invalid default: " + problem);
            }
        }
        return new Field(name, schema, schemaMap, title, description, required, kind,
                List.copyOf(choices), defaultValue, hasDefault);
    }

    // Declines a field that uses a keyword outside the form subset this kind of field can show.
    private static void allowKeywords(String name, JsonNode schema, Set<String> allowed) {
        for (Map.Entry<String, JsonNode> entry : schema.properties()) {
            if (!allowed.contains(entry.getKey())) {
                throw new UnsupportedForm("field \"" + name + "\" uses \"" + entry.getKey()
                        + "\", which a form cannot show");
            }
        }
    }
    private static Optional<List<Choice>> parseChoices(JsonNode schema, String fieldName) {
        for (String key : List.of("oneOf", "anyOf")) {
            JsonNode options = schema.path(key);
            if (!options.isMissingNode() && !options.isNull()) {
                if (!options.isArray() || options.isEmpty()) {
                throw new UnsupportedForm("field \"" + fieldName + "\" has an invalid " + key);
            }
                List<Choice> choices = new ArrayList<>();
                for (JsonNode option : options.values()) {
                    if (!option.isObject() || !option.path("const").isString()) {
                        throw new UnsupportedForm("field \"" + fieldName + "\" has a choice that is not a string");
                    }
                    allowKeywords(fieldName, option, Set.of("const", "title", "description"));
                    String value = option.path("const").stringValue();
                    String label = text(option, "title", value);
                    String description = text(option, "description", "");
                    choices.add(new Choice(value, description.isBlank() ? label : label + " - " + description));
                }
                return Optional.of(choices);
            }
        }
        JsonNode enumNode = schema.path("enum");
        if (!enumNode.isMissingNode() && !enumNode.isNull()) {
            if (!enumNode.isArray() || enumNode.isEmpty()) {
                throw new UnsupportedForm("field \"" + fieldName + "\" has an invalid enum");
            }
            List<Choice> choices = new ArrayList<>();
            for (JsonNode option : enumNode.values()) {
                if (!option.isString()) {
                    throw new UnsupportedForm("field \"" + fieldName + "\" has a choice that is not a string");
                }
                choices.add(new Choice(option.stringValue(), option.stringValue()));
            }
            return Optional.of(choices);
        }
        return Optional.empty();
    }
    private static Object parseDefault(String name, Kind kind, List<Choice> choices, JsonNode node) {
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
                if (!node.isString() || choiceIndex(choices, node.stringValue()) < 0) {
                    throw new UnsupportedForm("field \"" + name + "\" has a default that is not a choice");
                }
                yield node.stringValue();
            }
            case SEVERAL_CHOICES -> {
                if (!node.isArray()) throw new UnsupportedForm("field \"" + name + "\" has a default that is not a list");
                List<String> values = new ArrayList<>();
                for (JsonNode item : node.values()) {
                    if (!item.isString() || choiceIndex(choices, item.stringValue()) < 0) {
                        throw new UnsupportedForm("field \"" + name + "\" has a default that is not a choice");
                    }
                    values.add(item.stringValue());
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
        String problem = valueError(field.schemaMap(), field.name(), value);
        if (problem != null) {
            throw new WrongEntry(problem);
        }
        if (value instanceof String textValue) {
            String formatProblem = formatError(field.schema(), textValue);
            if (formatProblem != null) {
                throw new WrongEntry(formatProblem);
            }
        }
        return value;
    }
    private static int parseChoiceIndex(String input, int count) {
        int index;
        try {
            index = Integer.parseInt(input);
        } catch (NumberFormatException e) {
            index = 0;
        }
        if (index < 1 || index > count) throw new WrongEntry("enter a number from 1 to " + count + ".");
        return index - 1;
    }
    private static List<String> parseSeveralChoices(Field field, String input) {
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
        List<String> values = new ArrayList<>();
        for (int index : selected) {
            values.add(field.choices().get(index).value());
        }
        return values;
    }

    // Checks one value against its field schema using the SDK validator.
    private static String valueError(Map<String, Object> schemaMap, String name, Object value) {
        Map<String, Object> wrapper = Map.of(
                "type", "object", "properties", Map.of(name, schemaMap), "required", List.of(name));
        try {
            JsonSchemaValidator.ValidationResponse response = VALIDATOR.validate(wrapper, Map.of(name, value));
            return response == null || response.valid() ? null : clean(response.errorMessage(), name);
        } catch (RuntimeException e) {
            return "invalid entry.";
        }
    }

    static int choiceIndex(List<Choice> choices, Object value) {
        for (int i = 0; i < choices.size(); i++) {
            if (choices.get(i).value().equals(value)) {
                return i;
            }
        }
        return -1;
    }

    // The SDK validator checks structure and limits but not string formats by default.
    private static String formatError(JsonNode schema, String value) {
        String format = text(schema, "format", null);
        if (format != null && !validFormat(format, value)) {
            return "must be a valid " + format + ".";
        }
        return null;
    }
    private static boolean validFormat(String format, String value) {
        try {
            return switch (format) {
                case "email" -> value.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
                case "uri" -> validUri(value);
                case "date" -> {
                    LocalDate.parse(value);
                    yield true;
                }
                case "date-time" -> {
                    OffsetDateTime.parse(value);
                    yield true;
                }
                default -> false;
            };
        } catch (DateTimeParseException | IllegalArgumentException e) {
            return false;
        }
    }
    private static boolean validUri(String value) {
        try {
            return new URI(value).isAbsolute();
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
        String cleaned = message;
        String prefix = "Validation failed: JSON schema validation errors: ";
        if (cleaned.startsWith(prefix)) cleaned = cleaned.substring(prefix.length());
        if (cleaned.startsWith("[") && cleaned.endsWith("]")) {
            cleaned = cleaned.substring(1, cleaned.length() - 1);
        }
        if (name != null) cleaned = cleaned.replace("/" + name + ": ", "").replace("/" + name + ":", "");
        return LlmErrors.oneLine(cleaned).trim();
    }
    private static String text(JsonNode node, String key, String fallback) {
        JsonNode value = node == null ? null : node.path(key);
        return value != null && value.isString() && !value.stringValue().isBlank()
                ? value.stringValue() : fallback;
    }
}
