package com.ghostchu.peerbanhelper.web.openapi;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** Small schema combinators for map-shaped payloads documented at their route registration. */
public final class ApiSchemas {
    private ApiSchemas() {}

    public static JsonObject type(String type) {
        return SchemaGenerator.type(type);
    }

    public static JsonObject object(Object... fields) {
        if (fields.length % 2 != 0)
            throw new IllegalArgumentException("Expected name/schema pairs");
        var properties = new JsonObject();
        for (int i = 0; i < fields.length; i += 2)
            properties.add((String) fields[i], (JsonObject) fields[i + 1]);
        return SchemaGenerator.object(properties);
    }

    public static JsonObject required(Object... fields) {
        var schema = object(fields);
        schema.add(
                "required",
                SchemaGenerator.strings(
                        schema.getAsJsonObject("properties").keySet().toArray(String[]::new)));
        return schema;
    }

    public static JsonObject array(JsonObject items) {
        var schema = type("array");
        schema.add("items", items);
        return schema;
    }

    public static JsonObject map(JsonObject values) {
        var schema = type("object");
        schema.add("additionalProperties", values);
        return schema;
    }

    public static JsonObject enumeration(String... values) {
        var schema = type("string");
        schema.add("enum", SchemaGenerator.strings(values));
        return schema;
    }

    public static JsonObject nullable(JsonObject value) {
        var alternatives = new JsonArray();
        alternatives.add(value);
        alternatives.add(type("null"));
        var schema = new JsonObject();
        schema.add("anyOf", alternatives);
        return schema;
    }

    public static JsonObject described(JsonObject schema, String description) {
        schema.addProperty("description", description);
        return schema;
    }
}
