package com.ghostchu.peerbanhelper.web.openapi;

import com.ghostchu.peerbanhelper.web.Role;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.javalin.Javalin;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ExtendedContractTest {
    @Test
    void customParametersPlainTextBodiesAndRawResponsesKeepTheirWireShape() {
        var app = Javalin.create();
        var routes = new DocumentedRoutes(app.unsafe.routes);
        var original = ApiDoc.json("Save script", Void.class);
        routes.put("/api/script/{id}", ctx -> {}, Role.USER_WRITE,
                original.tag("Scripts").description("Write UTF-8 source")
                        .body("text/plain", String.class)
                        .parameter("id", "path", true, "Supported script filename", s -> ApiSchemas.enumeration("rule.av")));
        routes.get("/api/raw", ctx -> {},
                ApiDoc.raw("Raw counters", "application/json", Object.class)
                        .tag("Monitoring").payload(s -> ApiSchemas.required("count", s.schema(Long.class)))
                        .timeRange(), Role.USER_READ, Role.PBH_PLUS);
        routes.get("/api/redirect", ctx -> {}, ApiDoc.empty("Redirect", 302).tag("Utilities"));
        var paths = OpenApiDocument.generate(app.unsafe.internalRouter.allHttpHandlers()).getAsJsonObject("paths");
        var script = paths.getAsJsonObject("/api/script/{id}").getAsJsonObject("put");
        assertEquals(List.of("text/plain"), script.getAsJsonObject("requestBody").getAsJsonObject("content").keySet().stream().toList());
        assertEquals(1, script.getAsJsonArray("parameters").size());
        assertEquals("rule.av", script.getAsJsonArray("parameters").get(0).getAsJsonObject()
                .getAsJsonObject("schema").getAsJsonArray("enum").get(0).getAsString());
        assertNull(original.bodySchema());
        assertNull(original.options().tag());
        var raw = paths.getAsJsonObject("/api/raw").getAsJsonObject("get");
        var schema = raw.getAsJsonObject("responses").getAsJsonObject("200").getAsJsonObject("content")
                .getAsJsonObject("application/json").getAsJsonObject("schema");
        assertTrue(schema.getAsJsonObject("properties").has("count"));
        assertFalse(schema.getAsJsonObject("properties").has("data"));
        assertTrue(raw.getAsJsonObject("responses").has("402"));
        raw.getAsJsonArray("parameters").forEach(parameter -> {
            assertTrue(parameter.getAsJsonObject().get("required").getAsBoolean());
            assertEquals("int64", parameter.getAsJsonObject().getAsJsonObject("schema").get("format").getAsString());
        });
        var redirect = paths.getAsJsonObject("/api/redirect").getAsJsonObject("get");
        assertFalse(redirect.has("security"));
        var response = redirect.getAsJsonObject("responses").getAsJsonObject("302");
        assertFalse(response.has("content"));
        assertTrue(response.getAsJsonObject("headers").has("Location"));
    }

    @Test
    void parameterOverridesAndNullablePayloadsSurviveBuilderChaining() {
        var app = Javalin.create();
        new DocumentedRoutes(app.unsafe.routes).get("/api/example", ctx -> {}, Role.USER_READ,
                ApiDoc.json("Optional result", String.class).nullablePayload().tag("Example")
                        .query(ApiDoc.Query.PAGE)
                        .query("pageSize", false, "Custom default", Integer.class));
        JsonObject operation = OpenApiDocument.generate(app.unsafe.internalRouter.allHttpHandlers())
                .getAsJsonObject("paths").getAsJsonObject("/api/example").getAsJsonObject("get");
        assertEquals(1, operation.getAsJsonArray("parameters").asList().stream().map(JsonElement::getAsJsonObject)
                .filter(p -> p.get("name").getAsString().equals("pageSize")).count());
        var data = operation.getAsJsonObject("responses").getAsJsonObject("200").getAsJsonObject("content")
                .getAsJsonObject("application/json").getAsJsonObject("schema").getAsJsonObject("properties")
                .getAsJsonObject("data").getAsJsonArray("anyOf");
        assertEquals("string", data.get(0).getAsJsonObject().get("type").getAsString());
        assertEquals("null", data.get(1).getAsJsonObject().get("type").getAsString());
    }
}
