package com.ghostchu.peerbanhelper.web.openapi;

import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.json.JsonUtil;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.annotations.JsonAdapter;
import com.google.gson.annotations.SerializedName;
import com.google.gson.internal.GsonTypes;

import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

public final class SchemaGenerator {
    private static final String REFERENCE_PREFIX = "#/components/schemas/";
    private final Gson gson = JsonUtil.standard();
    private final Map<Type, String> componentNames = new HashMap<>();
    private final JsonObject components = new JsonObject();

    public JsonObject schema(Type type) {
        if (type == null) {
            return type("null");
        }
        if (type instanceof WildcardType wildcard) {
            return schema(wildcard.getUpperBounds()[0]);
        }

        Class<?> raw = GsonTypes.getRawType(type);
        if (excludedClass(raw)) {
            return type("null");
        }
        JsonObject scalar = scalarSchema(raw);
        if (scalar != null) {
            return scalar;
        }
        if (raw.isArray()) {
            return array(schema(GsonTypes.getArrayComponentType(type)));
        }
        if (Collection.class.isAssignableFrom(raw)) {
            return array(schema(GsonTypes.getCollectionElementType(type, raw)));
        }
        if (Map.class.isAssignableFrom(raw)) {
            return mapSchema(type, raw);
        }
        return component(type, raw);
    }

    public JsonObject inline(Type type) {
        JsonObject schema = schema(type);
        if (schema.has("$ref")) {
            String name = schema.get("$ref").getAsString().substring(REFERENCE_PREFIX.length());
            return components.getAsJsonObject(name).deepCopy();
        }
        return schema;
    }

    public JsonObject components() {
        return components.deepCopy();
    }

    private static JsonObject scalarSchema(Class<?> raw) {
        if (raw == String.class || raw == char.class || raw == Character.class) {
            return type("string");
        }
        if (raw == boolean.class || raw == Boolean.class) {
            return type("boolean");
        }
        if (raw == byte.class || raw == Byte.class || raw == short.class || raw == Short.class
                || raw == int.class || raw == Integer.class || raw == AtomicInteger.class) {
            return formatted("integer", "int32");
        }
        if (raw == long.class || raw == Long.class || raw == AtomicLong.class) {
            return formatted("integer", "int64");
        }
        if (raw == float.class || raw == Float.class) {
            return formatted("number", "float");
        }
        if (raw == double.class || raw == Double.class) {
            return formatted("number", "double");
        }
        if (raw == BigInteger.class) {
            return type("integer");
        }
        if (Number.class.isAssignableFrom(raw)) {
            return type("number");
        }
        if (raw == OffsetDateTime.class || raw == Timestamp.class) {
            return described(formatted("integer", "int64"), "Unix timestamp in milliseconds.");
        }
        if (InetAddress.class.isAssignableFrom(raw)) {
            return described(type("string"), "IPv4 or IPv6 address.");
        }
        if (raw == UUID.class) {
            return formatted("string", "uuid");
        }
        if (raw == URI.class || raw == URL.class) {
            return formatted("string", "uri");
        }
        if (raw == void.class || raw == Void.class || raw == JsonNull.class) {
            return type("null");
        }
        if (raw == JsonObject.class) {
            JsonObject schema = type("object");
            schema.addProperty("additionalProperties", true);
            return schema;
        }
        if (raw == JsonArray.class) {
            return type("array");
        }
        if (raw == JsonPrimitive.class) {
            JsonObject schema = new JsonObject();
            schema.add("type", strings("string", "number", "boolean"));
            return schema;
        }
        if (raw == Object.class || raw == JsonElement.class) {
            return new JsonObject();
        }
        return null;
    }

    private JsonObject mapSchema(Type type, Class<?> raw) {
        Type[] keyAndValue = GsonTypes.getMapKeyAndValueTypes(type, raw);
        JsonObject value = schema(keyAndValue[1]);
        JsonObject object = type("object");
        object.add("additionalProperties", value);
        Class<?> key = GsonTypes.getRawType(keyAndValue[0]);
        if ((key.isEnum() && !key.isAnnotationPresent(JsonAdapter.class))
                || (scalarSchema(key) != null && key != Object.class
                && key != JsonElement.class && key != JsonObject.class && key != JsonArray.class)) {
            return object;
        }

        // Gson writes key-value pairs when any key is serialized as a JSON array or object.
        JsonArray tupleItems = new JsonArray();
        tupleItems.add(schema(keyAndValue[0]));
        tupleItems.add(value.deepCopy());
        JsonObject tuple = type("array");
        tuple.add("prefixItems", tupleItems);
        tuple.addProperty("minItems", 2);
        tuple.addProperty("maxItems", 2);
        return anyOf(object, array(tuple));
    }

    private JsonObject component(Type type, Class<?> raw) {
        Type key = GsonTypes.canonicalize(type);
        String name = componentNames.get(key);
        if (name == null) {
            String baseName = componentName(type);
            name = baseName;
            for (int suffix = 2; components.has(name); suffix++) {
                name = baseName + "_" + suffix;
            }
            componentNames.put(key, name);
            components.add(name, new JsonObject());
            JsonObject definition;
            if (raw.isEnum()) {
                definition = enumSchema(raw);
            } else if (raw == TranslationComponent.class) {
                definition = translationSchema();
            } else {
                definition = objectSchema(type, raw);
            }
            components.add(name, definition);
        }
        JsonObject reference = new JsonObject();
        reference.addProperty("$ref", REFERENCE_PREFIX + name);
        return reference;
    }

    private static String componentName(Type type) {
        Class<?> raw = GsonTypes.getRawType(type);
        if (raw.isArray()) {
            return componentName(GsonTypes.getArrayComponentType(type)) + "Array";
        }
        if (type instanceof TypeVariable<?> variable) {
            return variable.getName();
        }
        String name = raw.getSimpleName();
        if (type instanceof ParameterizedType parameterized) {
            for (Type argument : parameterized.getActualTypeArguments()) {
                name += "_" + componentName(argument);
            }
        }
        return name.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private JsonObject objectSchema(Type type, Class<?> raw) {
        JsonObject properties = new JsonObject();
        List<String> required = new ArrayList<>();
        for (Class<?> current = raw; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (excludedField(field)) {
                    continue;
                }
                SerializedName serializedName = field.getAnnotation(SerializedName.class);
                String name = serializedName == null ? gson.fieldNamingStrategy().translateName(field) : serializedName.value();
                JsonObject property = schema(GsonTypes.resolve(type, raw, field.getGenericType()));
                // ApiField's FIELD target also makes record component annotations available here.
                ApiField documentation = field.getAnnotation(ApiField.class);
                if (documentation != null) {
                    if (documentation.nullable()) {
                        property = nullable(property);
                    }
                    property.addProperty("description", documentation.value());
                    if (documentation.required()) {
                        required.add(name);
                    }
                    if (documentation.minLength() >= 0) {
                        property.addProperty("minLength", documentation.minLength());
                    }
                    if (documentation.values().length > 0) {
                        addAllowedValues(property, documentation);
                    }
                }
                properties.add(name, property);
            }
        }
        return object(properties, required.toArray(String[]::new));
    }

    private JsonObject enumSchema(Class<?> raw) {
        JsonArray values = new JsonArray();
        Set<String> types = new HashSet<>();
        JsonObject descriptions = new JsonObject();
        for (Object value : raw.getEnumConstants()) {
            JsonElement serialized = gson.toJsonTree(value, raw);
            values.add(serialized);
            String valueType = jsonType(serialized);
            types.add(valueType);
            try {
                ApiField documentation = raw.getField(((Enum<?>) value).name()).getAnnotation(ApiField.class);
                if (documentation != null) {
                    String wireValue = valueType.equals("string") ? serialized.getAsString() : serialized.toString();
                    descriptions.addProperty(wireValue, documentation.value());
                }
            } catch (NoSuchFieldException e) {
                throw new IllegalStateException("Missing enum constant field on " + raw.getName(), e);
            }
        }
        if (types.contains("number")) {
            types.remove("integer");
        }
        JsonObject schema = types.size() == 1 ? type(types.iterator().next()) : new JsonObject();
        addEnum(schema, values, descriptions);
        return schema;
    }

    private static void addAllowedValues(JsonObject schema, ApiField documentation) {
        JsonArray values = new JsonArray();
        JsonObject descriptions = new JsonObject();
        for (ApiField.Value option : documentation.values()) {
            values.add(option.value());
            descriptions.addProperty(option.value(), option.description());
        }
        if (documentation.nullable()) {
            values.add(JsonNull.INSTANCE);
        }
        addEnum(schema, values, descriptions);
    }

    private static void addEnum(JsonObject schema, JsonArray values, JsonObject descriptions) {
        schema.add("enum", values);
        if (descriptions.isEmpty()) {
            return;
        }
        schema.add("x-enumDescriptions", descriptions);
        String description = schema.has("description") ? schema.get("description").getAsString() + "\n\n" : "";
        String remarks = descriptions.entrySet().stream()
                .map(entry -> "- `" + entry.getKey() + "` — " + entry.getValue().getAsString())
                .collect(Collectors.joining("\n"));
        schema.addProperty("description", description + remarks);
    }

    private static String jsonType(JsonElement value) {
        if (value.isJsonNull()) {
            return "null";
        }
        if (value.isJsonArray()) {
            return "array";
        }
        if (value.isJsonObject()) {
            return "object";
        }
        JsonPrimitive primitive = value.getAsJsonPrimitive();
        if (primitive.isString()) {
            return "string";
        }
        if (primitive.isBoolean()) {
            return "boolean";
        }
        return primitive.getAsBigDecimal().stripTrailingZeros().scale() <= 0 ? "integer" : "number";
    }

    private JsonObject translationSchema() {
        JsonObject properties = new JsonObject();
        properties.add("key", described(type("string"), "Translation key."));
        properties.add("params", described(array(anyOf(type("string"), schema(TranslationComponent.class))),
                "Substitution values or nested translations."));
        return object(properties, "key", "params");
    }

    @SuppressWarnings("deprecation")
    private boolean excludedClass(Class<?> raw) {
        return gson.excluder().excludeClass(raw, true);
    }

    @SuppressWarnings("deprecation")
    private boolean excludedField(Field field) {
        return gson.excluder().excludeField(field, true);
    }

    static JsonObject type(String type) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", type);
        return schema;
    }

    static JsonObject object(JsonObject properties, String... required) {
        JsonObject schema = type("object");
        schema.add("properties", properties);
        if (required.length > 0) {
            schema.add("required", strings(required));
        }
        return schema;
    }

    static JsonArray strings(String... values) {
        JsonArray array = new JsonArray();
        for (String value : values) {
            array.add(value);
        }
        return array;
    }

    private static JsonObject formatted(String type, String format) {
        JsonObject schema = type(type);
        schema.addProperty("format", format);
        return schema;
    }

    private static JsonObject described(JsonObject schema, String description) {
        schema.addProperty("description", description);
        return schema;
    }

    private static JsonObject array(JsonObject items) {
        JsonObject schema = type("array");
        schema.add("items", items);
        return schema;
    }

    private static JsonObject nullable(JsonObject schema) {
        if (schema.isEmpty()) {
            return schema;
        }
        JsonElement schemaType = schema.get("type");
        if (schemaType != null) {
            if (schemaType.isJsonArray()) {
                schemaType.getAsJsonArray().add("null");
            } else if (!schemaType.getAsString().equals("null")) {
                schema.add("type", strings(schemaType.getAsString(), "null"));
            }
            return schema;
        }
        return anyOf(schema, type("null"));
    }

    private static JsonObject anyOf(JsonObject first, JsonObject second) {
        JsonArray alternatives = new JsonArray();
        alternatives.add(first);
        alternatives.add(second);
        JsonObject schema = new JsonObject();
        schema.add("anyOf", alternatives);
        return schema;
    }
}
