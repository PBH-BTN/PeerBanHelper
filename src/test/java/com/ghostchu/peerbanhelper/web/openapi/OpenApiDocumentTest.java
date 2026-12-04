package com.ghostchu.peerbanhelper.web.openapi;

import com.ghostchu.peerbanhelper.util.json.JsonUtil;
import com.ghostchu.peerbanhelper.util.query.PBHPage;
import com.ghostchu.peerbanhelper.util.query.Pageable;
import com.ghostchu.peerbanhelper.web.Role;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.annotations.SerializedName;
import io.javalin.Javalin;
import io.javalin.http.ForbiddenResponse;
import io.javalin.json.JsonMapper;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenApiDocumentTest {
    @Test
    void documentsPaginationAndGsonPayloadFromTheRegisteredRoute() throws Exception {
        Javalin app = fixture();
        try {
            app.start("127.0.0.1", 0);
            JsonObject document = generate(app);
            JsonObject paths = document.getAsJsonObject("paths");
            assertFalse(paths.has("/api/undocumented"));

            JsonObject list = paths.getAsJsonObject("/api/items/{group}").getAsJsonObject("get");
            assertEquals("List items in a group", list.get("summary").getAsString());
            JsonObject group = parameter(list, "group");
            assertEquals("path", group.get("in").getAsString());
            assertTrue(group.get("required").getAsBoolean());
            JsonObject pageParameter = parameter(list, "page");
            JsonObject sizeParameter = parameter(list, "pageSize");
            assertEquals("query", pageParameter.get("in").getAsString());
            assertEquals(1, pageParameter.getAsJsonObject("schema").get("default").getAsInt());
            assertEquals(10, sizeParameter.getAsJsonObject("schema").get("default").getAsInt());
            assertEquals("query", parameter(list, "orderBy").get("in").getAsString());

            JsonObject envelope = responseSchema(document, list, "200", "application/json");
            assertEquals(Set.of("success", "message", "data"), envelope.getAsJsonObject("properties").keySet());
            assertEquals(JsonParser.parseString("[\"success\",\"message\",\"data\"]"), envelope.get("required"));
            JsonObject page = property(document, envelope, "data");
            assertEquals(Set.of("page", "size", "total", "results"), page.getAsJsonObject("properties").keySet());
            for (JsonElement field : page.getAsJsonObject("properties").asMap().values()) {
                assertFalse(field.getAsJsonObject().get("description").getAsString().isBlank());
            }
            JsonObject results = property(document, page, "results");
            assertEquals("array", results.get("type").getAsString());
            JsonObject itemSchema = resolve(document, results.getAsJsonObject("items"));
            assertEquals(Set.of("item_name", "state"), itemSchema.getAsJsonObject("properties").keySet());
            assertEquals("Display name for this item.",
                    itemSchema.getAsJsonObject("properties").getAsJsonObject("item_name").get("description").getAsString());
            JsonObject states = property(document, itemSchema, "state");
            assertEquals(JsonParser.parseString("[\"ready-to-use\",\"DISABLED\"]"), states.get("enum"));
            JsonObject descriptions = states.getAsJsonObject("x-enumDescriptions");
            assertEquals("The item can be used.", descriptions.get("ready-to-use").getAsString());
            assertEquals("The item is turned off.", descriptions.get("DISABLED").getAsString());

            try (HttpClient client = HttpClient.newHttpClient()) {
                HttpRequest request = request(app, "/api/items/example?page=2&pageSize=4").GET().build();
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
                JsonObject body = JsonParser.parseString(response.body()).getAsJsonObject();
                assertEquals(envelope.getAsJsonObject("properties").keySet(), body.keySet());
                JsonObject actualPage = body.getAsJsonObject("data");
                assertEquals(page.getAsJsonObject("properties").keySet(), actualPage.keySet());
                assertEquals(2, actualPage.get("page").getAsInt());
                assertEquals(4, actualPage.get("size").getAsInt());
                JsonObject item = actualPage.getAsJsonArray("results").get(0).getAsJsonObject();
                assertEquals(itemSchema.getAsJsonObject("properties").keySet(), item.keySet());
                assertEquals("example", item.get("item_name").getAsString());
                assertTrue(states.getAsJsonArray("enum").contains(item.get("state")));

                HttpRequest write = request(app, "/api/items/readonly")
                        .POST(HttpRequest.BodyPublishers.noBody()).build();
                assertEquals(403, client.send(write, HttpResponse.BodyHandlers.discarding()).statusCode());
                HttpRequest allowedWrite = request(app, "/api/items/readonly").header("Test-Write", "true")
                        .POST(HttpRequest.BodyPublishers.noBody()).build();
                var invalid = client.send(allowedWrite, HttpResponse.BodyHandlers.ofString());
                assertEquals(422, invalid.statusCode());
                assertEquals("", invalid.body());
            }
        } finally {
            app.stop();
        }
    }

    @Test
    void documentsRequestConstraintsRolesAndSpecialResponses() {
        JsonObject document = generate(fixture());
        JsonObject paths = document.getAsJsonObject("paths");
        JsonObject post = paths.getAsJsonObject("/api/items/{group}").getAsJsonObject("post");
        JsonObject request = post.getAsJsonObject("requestBody");
        assertTrue(request.get("required").getAsBoolean());
        JsonObject body = resolve(document, content(request, "application/json").getAsJsonObject("schema"));
        assertEquals(JsonParser.parseString("[\"display_name\"]"), body.get("required"));
        JsonObject name = property(document, body, "display_name");
        assertEquals("Name for the new item.", name.get("description").getAsString());
        assertEquals(1, name.get("minLength").getAsInt());
        JsonObject note = property(document, body, "note");
        assertEquals(JsonParser.parseString("[\"string\",\"null\"]"), note.get("type"));

        assertTrue(post.getAsJsonObject("responses").has("201"));
        JsonObject invalid = response(post, "422");
        assertEquals("This group is read-only.", invalid.get("description").getAsString());
        assertFalse(invalid.has("content"));
        assertEquals(JsonParser.parseString("""
                [{"bearerAuth":[]},{"queryToken":[]},{"sessionCookie":[]}]
                """), post.get("security"));
        assertTrue(post.getAsJsonObject("responses").keySet().containsAll(Set.of("303", "403", "429")));

        JsonObject events = paths.getAsJsonObject("/api/items/events").getAsJsonObject("get");
        assertEquals(Set.of("text/event-stream"), response(events, "200").getAsJsonObject("content").keySet());
        JsonObject eventSchema = content(response(events, "200"), "text/event-stream")
                .getAsJsonObject("x-sse-data-schema");
        assertEquals(Set.of("item_name", "state"), resolve(document, eventSchema).getAsJsonObject("properties").keySet());
        assertFalse(events.has("security"));
        assertFalse(events.getAsJsonObject("responses").has("403"));

        JsonObject download = paths.getAsJsonObject("/api/items/download").getAsJsonObject("get");
        assertEquals(Set.of("application/octet-stream"), response(download, "200").getAsJsonObject("content").keySet());
        assertTrue(response(download, "200").getAsJsonObject("headers").has("Content-Disposition"));
        assertTrue(download.getAsJsonObject("responses").has("402"));
    }

    private static Javalin fixture() {
        Javalin app = Javalin.create(config -> {
            config.startup.showJavalinBanner = false;
            config.jsonMapper(new JsonMapper() {
                @Override
                public @NotNull String toJsonString(@NotNull Object value, @NotNull Type type) {
                    return JsonUtil.standard().toJson(value, type);
                }

                @Override
                public <T> @NotNull T fromJsonString(@NotNull String json, @NotNull Type type) {
                    return JsonUtil.standard().fromJson(json, type);
                }
            });
        });
        var routes = new DocumentedRoutes(app.unsafe.routes);
        app.unsafe.routes.get("/api/undocumented", ctx -> ctx.result("Hello"), Role.ANYONE);
        app.unsafe.routes.beforeMatched(ctx -> {
            if (ctx.routeRoles().contains(Role.USER_WRITE) && ctx.header("Test-Write") == null) {
                throw new ForbiddenResponse();
            }
        });
        routes.sse("/api/items/events", client -> {
            client.sendEvent(new Item("example", State.READY));
            client.close();
        }, Role.ANYONE, ApiDoc.events("Stream item changes", Item.class));
        routes.get("/api/items/download", ctx -> ctx.contentType("application/octet-stream")
                        .header("Content-Disposition", "attachment; filename=items.dat").result(new byte[]{1, 2, 3}),
                Role.PBH_PLUS, ApiDoc.attachment("Download item data", "application/octet-stream"));
        routes.get("/api/items/{group}", ctx -> {
            Pageable pageable = new Pageable(ctx);
            Item item = new Item(ctx.pathParam("group"), State.READY);
            ctx.json(new StdResp(true, null,
                    new PBHPage<>(pageable.getPage(), pageable.getSize(), 8, List.of(item))));
        }, Role.USER_READ, ApiDoc.paged("List items in a group", Item.class).query(ApiDoc.Query.PAGE, ApiDoc.Query.ORDER_BY));
        routes.post("/api/items/{group}", ctx -> {
            if (ctx.pathParam("group").equals("readonly")) {
                ctx.status(422);
                return;
            }
            NewItem body = ctx.bodyAsClass(NewItem.class);
            ctx.status(201).json(new StdResp(true, null, new Item(body.name(), State.READY)));
        }, Role.USER_WRITE, ApiDoc.json("Create an item", Item.class).status(201).body(NewItem.class)
                .errors(new ApiDoc.ErrorResponse(422, "This group is read-only.", true)));
        return app;
    }

    private static JsonObject generate(Javalin app) {
        return OpenApiDocument.generate(app.unsafe.internalRouter.allHttpHandlers());
    }

    private static HttpRequest.Builder request(Javalin app, String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
                .timeout(Duration.ofSeconds(10));
    }

    private static JsonObject parameter(JsonObject operation, String name) {
        return operation.getAsJsonArray("parameters").asList().stream()
                .map(JsonElement::getAsJsonObject)
                .filter(candidate -> name.equals(candidate.get("name").getAsString()))
                .findFirst().orElseThrow();
    }

    private static JsonObject property(JsonObject document, JsonObject schema, String name) {
        return resolve(document, schema.getAsJsonObject("properties").getAsJsonObject(name));
    }

    private static JsonObject response(JsonObject operation, String status) {
        return operation.getAsJsonObject("responses").getAsJsonObject(status);
    }

    private static JsonObject content(JsonObject message, String mediaType) {
        return message.getAsJsonObject("content").getAsJsonObject(mediaType);
    }

    private static JsonObject responseSchema(JsonObject document, JsonObject operation, String status, String mediaType) {
        return resolve(document, content(response(operation, status), mediaType).getAsJsonObject("schema"));
    }

    private static JsonObject resolve(JsonObject document, JsonObject schema) {
        if (!schema.has("$ref")) {
            return schema;
        }
        String reference = schema.get("$ref").getAsString();
        String prefix = "#/components/schemas/";
        assertTrue(reference.startsWith(prefix));
        return document.getAsJsonObject("components").getAsJsonObject("schemas")
                .getAsJsonObject(reference.substring(prefix.length()));
    }

    private record Item(
            @ApiField("Display name for this item.") @SerializedName(value = "item_name", alternate = "name") String name,
            @ApiField("Current item state.") State state) {}

    private record NewItem(
            @ApiField(value = "Name for the new item.", required = true, minLength = 1)
            @SerializedName("display_name") String name,
            @ApiField(value = "Optional note for this item.", nullable = true) String note) {}

    private enum State {
        @ApiField("The item can be used.") @SerializedName("ready-to-use") READY,
        @ApiField("The item is turned off.") DISABLED
    }
}
