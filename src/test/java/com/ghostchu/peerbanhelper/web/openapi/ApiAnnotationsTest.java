package com.ghostchu.peerbanhelper.web.openapi;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.ghostchu.peerbanhelper.web.Role;
import com.google.gson.JsonObject;

import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.sse.SseClient;

import org.junit.jupiter.api.Test;

class ApiAnnotationsTest {
    @Test
    void privateOverloadKeepsTheActualHandlerAndResolvesMetadataOnce() throws Exception {
        var fixture = new Fixture();
        DocumentedHandler handler = fixture::handle;
        CountingSchema.instances = 0;
        var app = Javalin.create();
        new DocumentedRoutes(app.unsafe.routes).post("/api/items/{id}", handler, Role.USER_WRITE);
        assertEquals(1, CountingSchema.instances);
        var context = mock(Context.class);
        handler.handle(context);
        handler.handle(context);
        verify(context, times(2)).status(201);
        document(app);
        document(app);
        assertEquals(1, CountingSchema.instances);
    }

    @Test
    void annotationsProduceTheSameContractAsExplicitMetadata() {
        var annotated = Javalin.create();
        var explicit = Javalin.create();
        var fixture = new Fixture();
        new DocumentedRoutes(annotated.unsafe.routes)
                .post("/api/items/{id}", fixture::handle, Role.USER_WRITE)
                .get("/api/static", Fixture::staticHandler, Role.USER_READ, Role.USER_WRITE)
                .sse("/api/events", fixture::events, Role.USER_READ);
        new DocumentedRoutes(explicit.unsafe.routes)
                .post(
                        "/api/items/{id}",
                        fixture::handle,
                        Role.USER_WRITE,
                        ApiDoc.paged("Items", String.class)
                                .tag("Test")
                                .status(201)
                                .body("application/vnd.test+json", new CountingSchema()::schema)
                                .query(ApiDoc.Query.PAGE)
                                .timeRange()
                                .query("filter", false, "Filter", String.class)
                                .errors(new ApiDoc.ErrorResponse(409, "Conflict", false)))
                .get(
                        "/api/static",
                        Fixture::staticHandler,
                        ApiDoc.json("Static", String.class).tag("Test"),
                        Role.USER_READ,
                        Role.USER_WRITE)
                .sse(
                        "/api/events",
                        fixture::events,
                        Role.USER_READ,
                        ApiDoc.events("Events", String.class).tag("Test"));
        assertEquals(document(explicit), document(annotated));
    }

    @Test
    void missingAnnotationsAndLambdaBodiesFailBeforeRegistrationButExplicitDocsWork() {
        var app = Javalin.create();
        var routes = new DocumentedRoutes(app.unsafe.routes);
        var fixture = new Fixture();
        assertThrows(
                IllegalArgumentException.class, () -> routes.get("/api/missing", fixture::missing));
        assertThrows(
                IllegalArgumentException.class,
                () -> routes.get("/api/lambda", ctx -> fixture.missing(ctx)));
        assertTrue(app.unsafe.internalRouter.allHttpHandlers().isEmpty());
        routes.get(
                "/api/explicit",
                ctx -> fixture.missing(ctx),
                Role.USER_READ,
                ApiDoc.json("Explicit", String.class).tag("Test"));
        routes.get(
                "/api/override",
                fixture::handle,
                Role.USER_READ,
                ApiDoc.json("Override", String.class).tag("Test"));
        assertEquals(
                "Override",
                document(app)
                        .getAsJsonObject("paths")
                        .getAsJsonObject("/api/override")
                        .getAsJsonObject("get")
                        .get("summary")
                        .getAsString());
    }

    @Test
    void rejectsConflictingSchemasWithHandlerContext() {
        DocumentedHandler handler = new Fixture()::invalid;
        var failure =
                assertThrows(IllegalArgumentException.class, () -> ApiAnnotations.resolve(handler));
        assertTrue(failure.getMessage().contains("invalid"));
        assertTrue(failure.getMessage().contains("Choose requestBody or requestSchema"));
    }

    @Test
    void inheritedReferenceFindsTheDeclaredHandler() {
        DocumentedHandler handler = new Child()::inherited;
        assertEquals("Inherited", ApiAnnotations.resolve(handler).summary());
    }

    private static JsonObject document(Javalin app) {
        return OpenApiDocument.generate(app.unsafe.internalRouter.allHttpHandlers());
    }

    static class Parent {
        @ApiOperation(summary = "Inherited", tag = "Test")
        public void inherited(Context ctx) {}
    }

    static class Child extends Parent {}

    private static class CountingSchema implements ApiSchemaProvider {
        static int instances;

        private CountingSchema() {
            instances++;
        }

        public JsonObject schema(SchemaGenerator schemas) {
            return schemas.schema(String.class);
        }
    }

    private static class Fixture {
        private void handle() {}

        @ApiOperation(
                summary = "Items",
                tag = "Test",
                status = 201,
                response = String.class,
                container = ApiOperation.Container.PAGE,
                requestSchema = CountingSchema.class,
                requestMediaType = "application/vnd.test+json",
                query = ApiDoc.Query.PAGE,
                timeRange = true,
                parameters = @ApiParameter(name = "filter", description = "Filter"),
                errors = @ApiError(status = 409, description = "Conflict"))
        private void handle(Context ctx) {
            ctx.status(201);
        }

        @ApiOperation(summary = "Static", tag = "Test", response = String.class)
        private static void staticHandler(Context ctx) {}

        @ApiOperation(
                summary = "Events",
                tag = "Test",
                kind = ApiDoc.ResponseKind.EVENTS,
                response = String.class)
        private void events(SseClient client) {}

        private void missing(Context ctx) {}

        @ApiOperation(
                summary = "Invalid",
                tag = "Test",
                requestBody = String.class,
                requestSchema = CountingSchema.class)
        private void invalid(Context ctx) {}
    }
}
