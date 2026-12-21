package com.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.InputFormat;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.PathType;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Loads the versioned event contracts ({@code event-contracts/v1/*.schema.json}, JSON Schema draft 2020-12)
 * and validates records with format assertions enabled (uuid, date-time, date).
 */
public class EventSchemaRegistry {
    public enum Entity { CLIENT, ACCOUNT, TRANSACTION }

    public static final String CONTRACT_VERSION = "v1";

    private final Map<Entity, JsonSchema> schemas = new EnumMap<>(Entity.class);

    public EventSchemaRegistry() {
        JsonSchemaFactory factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        SchemaValidatorsConfig config = SchemaValidatorsConfig.builder()
                .pathType(PathType.JSON_POINTER)
                .formatAssertionsEnabled(true)
                .build();
        for (Entity entity : Entity.values()) {
            String resource = resourceFor(entity);
            try (InputStream stream = EventSchemaRegistry.class.getClassLoader().getResourceAsStream(resource)) {
                if (stream == null) {
                    throw new IllegalStateException("Missing event contract on the classpath: " + resource);
                }
                schemas.put(entity, factory.getSchema(stream, InputFormat.JSON, config));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    public static String resourceFor(Entity entity) {
        return "event-contracts/" + CONTRACT_VERSION + "/" + entity.name().toLowerCase(java.util.Locale.ROOT)
                + "-event.schema.json";
    }

    /** Violations sorted by instance pointer so the primary finding is stable across runs. */
    public List<Violation> validate(Entity entity, JsonNode value) {
        List<Violation> violations = new ArrayList<>();
        for (ValidationMessage message : schemas.get(entity).validate(value)) {
            String pointer = message.getInstanceLocation() == null ? "" : message.getInstanceLocation().toString();
            if (pointer.isEmpty()) {
                pointer = "/";
            }
            if ("required".equals(message.getType()) && message.getProperty() != null) {
                pointer = ("/".equals(pointer) ? "" : pointer) + "/" + message.getProperty();
            }
            violations.add(new Violation(pointer, message.getType(), message.getMessage(),
                    expectedFor(message), actualAt(value, pointer, message.getType())));
        }
        violations.sort(Comparator.comparing(Violation::pointer).thenComparing(Violation::keyword));
        return violations;
    }

    private static String expectedFor(ValidationMessage message) {
        Object[] arguments = message.getArguments();
        return switch (message.getType()) {
            case "type" -> arguments != null && arguments.length > 1 ? String.valueOf(arguments[1]) : null;
            case "required" -> "present";
            case "format", "pattern", "enum", "const" ->
                    arguments != null && arguments.length > 0 ? String.valueOf(arguments[arguments.length - 1]) : null;
            default -> message.getType();
        };
    }

    private static String actualAt(JsonNode root, String pointer, String keyword) {
        if ("required".equals(keyword)) {
            return "missing";
        }
        JsonNode node = "/".equals(pointer) ? root : root.at(pointer);
        if (node == null || node.isMissingNode()) {
            return "missing";
        }
        String type = node.isTextual() ? "string" : node.isIntegralNumber() ? "integer" : node.isNumber() ? "number"
                : node.isBoolean() ? "boolean" : node.isNull() ? "null" : node.isArray() ? "array" : "object";
        return "type".equals(keyword) ? type : type + ":" + abbreviate(node.isTextual() ? node.asText() : node.toString());
    }

    private static String abbreviate(String value) {
        return value.length() > 40 ? value.substring(0, 40) + "..." : value;
    }

    public record Violation(String pointer, String keyword, String message, String expected, String actual) {
    }
}
