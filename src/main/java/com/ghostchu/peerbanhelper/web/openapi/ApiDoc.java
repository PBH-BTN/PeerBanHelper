package com.ghostchu.peerbanhelper.web.openapi;

import com.ghostchu.peerbanhelper.util.query.PBHPage;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import io.javalin.router.EndpointMetadata;

import java.lang.reflect.Type;
import java.util.List;

public record ApiDoc(String summary, int status, ResponseKind responseKind, Type responseType,
                     String mediaType, BodySchema bodySchema, List<Query> query, List<ErrorResponse> errors)
        implements EndpointMetadata {
    public ApiDoc {
        query = List.copyOf(query);
        errors = List.copyOf(errors);
    }

    public enum Query { PAGE, ORDER_BY, BAN_FILTERS }

    public enum ResponseKind { STD_RESP, EVENTS, ATTACHMENT }

    @FunctionalInterface
    public interface BodySchema {
        JsonObject render(SchemaGenerator schemas);
    }

    public record ErrorResponse(int status, String description, Type payloadType) {
        public ErrorResponse(int status, String description, boolean emptyBody) {
            this(status, description, emptyBody ? null : Void.class);
        }
    }

    public static ApiDoc json(String summary, Type payload) {
        return new ApiDoc(summary, 200, ResponseKind.STD_RESP, payload,
                "application/json", null, List.of(), List.of());
    }

    public static ApiDoc paged(String summary, Class<?> item) {
        return json(summary, TypeToken.getParameterized(PBHPage.class, item).getType());
    }

    public static ApiDoc events(String summary, Class<?> eventData) {
        return new ApiDoc(summary, 200, ResponseKind.EVENTS, eventData,
                "text/event-stream", null, List.of(), List.of());
    }

    public static ApiDoc attachment(String summary, String mediaType) {
        return new ApiDoc(summary, 200, ResponseKind.ATTACHMENT, null, mediaType, null, List.of(), List.of());
    }

    public ApiDoc status(int status) {
        return new ApiDoc(summary, status, responseKind, responseType, mediaType, bodySchema, query, errors);
    }

    public ApiDoc body(Type type) {
        return body(schemas -> schemas.schema(type));
    }

    public ApiDoc body(BodySchema schema) {
        return new ApiDoc(summary, status, responseKind, responseType, mediaType, schema, query, errors);
    }

    public ApiDoc query(Query... parameters) {
        return new ApiDoc(summary, status, responseKind, responseType, mediaType, bodySchema, List.of(parameters), errors);
    }

    public ApiDoc errors(ErrorResponse... responses) {
        return new ApiDoc(summary, status, responseKind, responseType, mediaType, bodySchema, query, List.of(responses));
    }
}
