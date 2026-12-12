package com.ghostchu.peerbanhelper.web.openapi;

import static com.ghostchu.peerbanhelper.web.openapi.SchemaGenerator.object;
import static com.ghostchu.peerbanhelper.web.openapi.SchemaGenerator.type;

import com.ghostchu.peerbanhelper.web.Role;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import io.javalin.router.Endpoint;
import io.javalin.router.ParsedEndpoint;
import io.javalin.security.Roles;
import io.javalin.security.RouteRole;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

public final class OpenApiDocument {
    private static final Pattern PATH_PARAMETER = Pattern.compile("\\{([^}]+)}");

    private OpenApiDocument() {}

    public static JsonObject generate(List<ParsedEndpoint> endpoints) {
        var schemas = new SchemaGenerator();
        var paths = new JsonObject();
        endpoints.stream()
                .map(parsed -> parsed.endpoint)
                .filter(endpoint -> endpoint.metadata(ApiDoc.class) != null)
                .sorted(
                        Comparator.comparing((Endpoint endpoint) -> endpoint.path)
                                .thenComparing(endpoint -> endpoint.method.name()))
                .forEach(
                        endpoint -> {
                            var doc = endpoint.metadata(ApiDoc.class);
                            var roles = endpoint.metadata(Roles.class);
                            if (!paths.has(endpoint.path)) {
                                paths.add(endpoint.path, new JsonObject());
                            }
                            var operation =
                                    operation(
                                            endpoint.path,
                                            doc,
                                            roles == null ? Set.of() : roles.getRoles(),
                                            schemas);
                            operation.addProperty(
                                    "operationId",
                                    endpoint.method.name().toLowerCase(Locale.ROOT)
                                            + "_"
                                            + endpoint.path
                                                    .replaceAll("[^a-zA-Z0-9]+", "_")
                                                    .replaceAll("^_|_$", ""));
                            paths.getAsJsonObject(endpoint.path)
                                    .add(
                                            endpoint.method.name().toLowerCase(Locale.ROOT),
                                            operation);
                        });

        var document = new JsonObject();
        document.addProperty("openapi", "3.1.0");
        var info = new JsonObject();
        info.addProperty("title", "PeerBanHelper API");
        info.addProperty("version", "1");
        info.addProperty(
                "description",
                "External integrations and internal WebUI APIs registered in this instance."
                    + " Disabled or unavailable modules are omitted. Internal APIs may change"
                    + " between releases. JSON responses normally use {success, message, data};"
                    + " HTTP 200 does not imply success=true. Timestamps are Unix milliseconds"
                    + " unless stated otherwise. Send a non-empty User-Agent. Authentication"
                    + " accepts a Bearer token, token query parameter, or authenticated JSESSIONID"
                    + " cookie. An Authorization header takes precedence over the token query"
                    + " parameter.");
        document.add("info", info);
        document.add("paths", paths);
        var components = new JsonObject();
        components.add("schemas", schemas.components());
        components.add("securitySchemes", securitySchemes());
        components.add("responses", commonResponses());
        document.add("components", components);
        return document;
    }

    private static JsonObject operation(
            String path, ApiDoc doc, Set<RouteRole> roles, SchemaGenerator schemas) {
        var operation = new JsonObject();
        operation.addProperty("summary", doc.summary());
        if (doc.options().tag() != null)
            operation.add("tags", SchemaGenerator.strings(doc.options().tag()));
        if (doc.options().description() != null)
            operation.addProperty("description", doc.options().description());
        if (doc.bodySchema() != null) {
            var body = new JsonObject();
            body.addProperty("required", true);
            body.add(
                    "content",
                    content(doc.options().requestMediaType(), doc.bodySchema().render(schemas)));
            operation.add("requestBody", body);
        }
        var parameters = new JsonArray();
        var pathParameters = PATH_PARAMETER.matcher(path);
        while (pathParameters.find()) {
            String name = pathParameters.group(1);
            parameters.add(
                    parameter(name, "path", true, "Identifier for " + name + ".", type("string")));
        }
        if (doc.query().contains(ApiDoc.Query.PAGE)) {
            var page = integerWithDefault(1);
            var pageSize = integerWithDefault(10);
            parameters.add(parameter("page", "query", false, "Page number, starting at 1.", page));
            parameters.add(
                    parameter("pageSize", "query", false, "Number of results per page.", pageSize));
        }
        if (doc.query().contains(ApiDoc.Query.BAN_FILTERS)) {
            parameters.add(
                    parameter(
                            "search",
                            "query",
                            false,
                            "Case-insensitive substring of the banned address or ban metadata.",
                            type("string")));
            parameters.add(parameter("reason", "query", false, "Case-insensitive substring of the localized ban reason.", type("string")));
            parameters.add(parameter("clientName", "query", false, "Case-insensitive client name substring.", type("string")));
            parameters.add(parameter("peerId", "query", false, "Case-insensitive peer ID substring.", type("string")));
            parameters.add(parameter("country", "query", false, "Country/region name substring or ISO code (case-insensitive).", type("string")));
            parameters.add(parameter("city", "query", false, "Case-insensitive city name substring.", type("string")));
            parameters.add(parameter("asn", "query", false, "Exact autonomous system number, optionally prefixed with AS.", type("string")));
            var ignoreDisconnect = type("boolean");
            ignoreDisconnect.addProperty("default", true);
            parameters.add(
                    parameter(
                            "ignoreBanForDisconnect",
                            "query",
                            false,
                            "Exclude disconnect-only bans. Bans marked hidden are always excluded.",
                            ignoreDisconnect));
        }
        if (doc.query().contains(ApiDoc.Query.ORDER_BY)) {
            var orderBy = type("array");
            orderBy.add("items", type("string"));
            var parameter =
                    parameter(
                            "orderBy",
                            "query",
                            false,
                            "Repeat to sort by multiple fields. Use field|desc for descending"
                                    + " order.",
                            orderBy);
            parameter.addProperty("style", "form");
            parameter.addProperty("explode", true);
            parameters.add(parameter);
        }
        for (var custom : doc.options().parameters()) {
            parameters
                    .asList()
                    .removeIf(
                            value ->
                                    value.getAsJsonObject()
                                                    .get("name")
                                                    .getAsString()
                                                    .equals(custom.name())
                                            && value.getAsJsonObject()
                                                    .get("in")
                                                    .getAsString()
                                                    .equals(custom.in()));
            parameters.add(
                    parameter(
                            custom.name(),
                            custom.in(),
                            custom.required(),
                            custom.description(),
                            custom.schema().render(schemas)));
        }
        if (!parameters.isEmpty()) {
            operation.add("parameters", parameters);
        }

        var responses = new JsonObject();
        responses.add(Integer.toString(doc.status()), success(doc, schemas));
        if (doc.options().jsonStringAlternative()) {
            responses
                    .getAsJsonObject(Integer.toString(doc.status()))
                    .getAsJsonObject("content")
                    .add(
                            "application/json",
                            content("application/json", stdResp(type("string")))
                                    .get("application/json"));
        }
        doc.errors()
                .forEach(
                        error ->
                                responses.add(
                                        Integer.toString(error.status()),
                                        error.payloadType() == null
                                                ? response(error.description(), null, null)
                                                : response(
                                                        error.description(),
                                                        "application/json",
                                                        stdResp(
                                                                schemas.schema(
                                                                        error.payloadType())))));
        if (!responses.has("500")) {
            responses.add("500", reference("InternalError"));
        }
        if (!roles.isEmpty() && !roles.contains(Role.ANYONE)) {
            var security = new JsonArray();
            for (String scheme : List.of("bearerAuth", "queryToken", "sessionCookie")) {
                var requirement = new JsonObject();
                requirement.add(scheme, new JsonArray());
                security.add(requirement);
            }
            operation.add("security", security);
            if (!responses.has("303")) responses.add("303", reference("NeedsInitialization"));
            if (!responses.has("403")) responses.add("403", reference("LoginRequired"));
            if (!responses.has("429")) responses.add("429", reference("TooManyLoginAttempts"));
            if (roles.contains(Role.PBH_PLUS)) {
                responses.add("402", reference("LicenseRequired"));
            }
        }
        if (roles.contains(Role.USER_WRITE) && !roles.contains(Role.ANYONE)) {
            addDemoModeResponse(responses);
        }
        operation.add("responses", responses);
        return operation;
    }

    private static void addDemoModeResponse(JsonObject responses) {
        String description = "Write operations are disabled in demo mode.";
        var demoSchema = stdResp(type("null"));
        if (!responses.has("400")) {
            responses.add("400", response(description, "application/json", demoSchema));
            return;
        }
        var existing = responses.getAsJsonObject("400");
        existing.addProperty(
                "description", existing.get("description").getAsString() + " " + description);
        if (!existing.has("content")) {
            existing.add("content", content("application/json", demoSchema));
            return;
        }
        var schema = existing.getAsJsonObject("content").getAsJsonObject("application/json");
        if (!demoSchema.equals(schema.get("schema"))) {
            var alternatives = new JsonArray();
            alternatives.add(schema.get("schema"));
            alternatives.add(demoSchema);
            var either = new JsonObject();
            either.add("anyOf", alternatives);
            schema.add("schema", either);
        }
    }

    private static JsonObject success(ApiDoc doc, SchemaGenerator schemas) {
        var payload =
                doc.options().responseSchema() == null
                        ? schemas.schema(doc.responseType())
                        : doc.options().responseSchema().render(schemas);
        return switch (doc.responseKind()) {
            case STD_RESP -> response(doc.summary(), doc.mediaType(), stdResp(payload));
            case RAW -> response(doc.summary(), doc.mediaType(), payload);
            case EMPTY -> {
                var response = response(doc.summary(), null, null);
                if (doc.status() >= 300 && doc.status() < 400) {
                    addHeader(response, "Location", "Redirect destination URL.");
                }
                yield response;
            }
            case EVENTS -> {
                var response =
                        response(
                                doc.summary(),
                                doc.mediaType(),
                                described(
                                        type("string"),
                                        "Server-sent events with JSON in each data field."));
                response.getAsJsonObject("content")
                        .getAsJsonObject(doc.mediaType())
                        .add("x-sse-data-schema", payload);
                yield response;
            }
            case ATTACHMENT -> {
                var response = response(doc.summary(), doc.mediaType(), null);
                addHeader(response, "Content-Disposition", "Attachment filename.");
                yield response;
            }
        };
    }

    private static JsonObject securitySchemes() {
        var schemes = new JsonObject();
        var bearer = type("http");
        bearer.addProperty("scheme", "bearer");
        schemes.add("bearerAuth", bearer);
        schemes.add("queryToken", apiKey("query", "token"));
        schemes.add("sessionCookie", apiKey("cookie", "JSESSIONID"));
        return schemes;
    }

    private static JsonObject apiKey(String location, String name) {
        var scheme = type("apiKey");
        scheme.addProperty("in", location);
        scheme.addProperty("name", name);
        return scheme;
    }

    private static JsonObject commonResponses() {
        var responses = new JsonObject();
        var initProperties = new JsonObject();
        initProperties.add(
                "location", described(type("string"), "Path to the initialization page."));
        var initialization =
                response(
                        "PeerBanHelper needs initialization.",
                        "application/json",
                        stdResp(object(initProperties, "location")));
        addHeader(initialization, "Location", "Path to the initialization page.");
        responses.add("NeedsInitialization", initialization);
        responses.add(
                "LoginRequired",
                response("Login required.", "application/json", stdResp(type("null"))));
        responses.add(
                "TooManyLoginAttempts",
                response("Too many login attempts.", "application/json", stdResp(type("null"))));
        responses.add(
                "LicenseRequired",
                response(
                        "PBH Plus license required.", "application/json", stdResp(type("string"))));
        responses.add(
                "InternalError",
                response("Internal server error.", "application/json", stdResp(type("null"))));
        return responses;
    }

    private static JsonObject reference(String name) {
        var response = new JsonObject();
        response.addProperty("$ref", "#/components/responses/" + name);
        return response;
    }

    private static JsonObject integerWithDefault(long value) {
        var schema = type("integer");
        schema.addProperty("format", "int64");
        schema.addProperty("default", value);
        return schema;
    }

    private static JsonObject parameter(
            String name, String in, boolean required, String description, JsonObject schema) {
        var parameter = new JsonObject();
        parameter.addProperty("name", name);
        parameter.addProperty("in", in);
        parameter.addProperty("required", required);
        parameter.addProperty("description", description);
        parameter.add("schema", schema);
        return parameter;
    }

    private static JsonObject stdResp(JsonObject payload) {
        var properties = new JsonObject();
        properties.add("success", described(type("boolean"), "Whether the operation succeeded."));
        var message = new JsonObject();
        message.add("type", SchemaGenerator.strings("string", "null"));
        properties.add("message", described(message, "Localized message, when provided."));
        properties.add("data", described(payload, "Operation payload."));
        return object(properties, "success", "message", "data");
    }

    private static JsonObject described(JsonObject schema, String description) {
        schema.addProperty("description", description);
        return schema;
    }

    private static JsonObject response(String description, String mediaType, JsonObject schema) {
        var response = new JsonObject();
        response.addProperty("description", description);
        if (mediaType != null) {
            response.add("content", content(mediaType, schema));
        }
        return response;
    }

    private static JsonObject content(String mediaType, JsonObject schema) {
        var media = new JsonObject();
        if (schema != null) {
            media.add("schema", schema);
        }
        var content = new JsonObject();
        content.add(mediaType, media);
        return content;
    }

    private static void addHeader(JsonObject response, String name, String description) {
        var header = new JsonObject();
        header.addProperty("description", description);
        header.add("schema", type("string"));
        var headers = new JsonObject();
        headers.add(name, header);
        response.add("headers", headers);
    }
}
