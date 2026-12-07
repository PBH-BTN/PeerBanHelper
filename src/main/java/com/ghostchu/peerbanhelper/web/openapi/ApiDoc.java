package com.ghostchu.peerbanhelper.web.openapi;

import com.ghostchu.peerbanhelper.util.query.PBHPage;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;

import io.javalin.router.EndpointMetadata;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;

public record ApiDoc(
        String summary,
        int status,
        ResponseKind responseKind,
        Type responseType,
        String mediaType,
        BodySchema bodySchema,
        List<Query> query,
        List<ErrorResponse> errors,
        Options options)
        implements EndpointMetadata {
    public ApiDoc(
            String summary,
            int status,
            ResponseKind responseKind,
            Type responseType,
            String mediaType,
            BodySchema bodySchema,
            List<Query> query,
            List<ErrorResponse> errors) {
        this(
                summary,
                status,
                responseKind,
                responseType,
                mediaType,
                bodySchema,
                query,
                errors,
                Options.DEFAULT);
    }

    public ApiDoc {
        query = List.copyOf(query);
        errors = List.copyOf(errors);
    }

    public enum Query {
        PAGE,
        ORDER_BY,
        BAN_FILTERS
    }

    public enum ResponseKind {
        STD_RESP,
        EVENTS,
        ATTACHMENT,
        RAW,
        EMPTY
    }

    public record Parameter(
            String name, String in, boolean required, String description, BodySchema schema) {}

    public record Options(
            String tag,
            String description,
            String requestMediaType,
            BodySchema responseSchema,
            List<Parameter> parameters,
            boolean jsonStringAlternative) {
        static final Options DEFAULT =
                new Options(null, null, "application/json", null, List.of(), false);

        public Options {
            parameters = List.copyOf(parameters);
        }
    }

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
        return new ApiDoc(
                summary,
                200,
                ResponseKind.STD_RESP,
                payload,
                "application/json",
                null,
                List.of(),
                List.of());
    }

    public static ApiDoc paged(String summary, Class<?> item) {
        return json(summary, TypeToken.getParameterized(PBHPage.class, item).getType());
    }

    public static ApiDoc list(String summary, Type item) {
        return json(summary, TypeToken.getParameterized(List.class, item).getType());
    }

    public static ApiDoc raw(String summary, String mediaType, Type payload) {
        return new ApiDoc(
                summary, 200, ResponseKind.RAW, payload, mediaType, null, List.of(), List.of());
    }

    public static ApiDoc empty(String summary, int status) {
        return new ApiDoc(
                summary, status, ResponseKind.EMPTY, null, null, null, List.of(), List.of());
    }

    public static ApiDoc events(String summary, Class<?> eventData) {
        return new ApiDoc(
                summary,
                200,
                ResponseKind.EVENTS,
                eventData,
                "text/event-stream",
                null,
                List.of(),
                List.of());
    }

    public static ApiDoc attachment(String summary, String mediaType) {
        return new ApiDoc(
                summary, 200, ResponseKind.ATTACHMENT, null, mediaType, null, List.of(), List.of());
    }

    public ApiDoc status(int status) {
        return new ApiDoc(
                summary,
                status,
                responseKind,
                responseType,
                mediaType,
                bodySchema,
                query,
                errors,
                options);
    }

    public ApiDoc body(Type type) {
        return body(schemas -> schemas.schema(type));
    }

    public ApiDoc body(BodySchema schema) {
        return new ApiDoc(
                summary,
                status,
                responseKind,
                responseType,
                mediaType,
                schema,
                query,
                errors,
                options);
    }

    public ApiDoc query(Query... parameters) {
        return new ApiDoc(
                summary,
                status,
                responseKind,
                responseType,
                mediaType,
                bodySchema,
                List.of(parameters),
                errors,
                options);
    }

    public ApiDoc errors(ErrorResponse... responses) {
        return new ApiDoc(
                summary,
                status,
                responseKind,
                responseType,
                mediaType,
                bodySchema,
                query,
                List.of(responses),
                options);
    }

    private ApiDoc options(Options value) {
        return new ApiDoc(
                summary,
                status,
                responseKind,
                responseType,
                mediaType,
                bodySchema,
                query,
                errors,
                value);
    }

    public ApiDoc tag(String value) {
        return options(
                new Options(
                        value,
                        options.description,
                        options.requestMediaType,
                        options.responseSchema,
                        options.parameters,
                        options.jsonStringAlternative));
    }

    public ApiDoc description(String value) {
        return options(
                new Options(
                        options.tag,
                        value,
                        options.requestMediaType,
                        options.responseSchema,
                        options.parameters,
                        options.jsonStringAlternative));
    }

    public ApiDoc payload(BodySchema value) {
        return options(
                new Options(
                        options.tag,
                        options.description,
                        options.requestMediaType,
                        value,
                        options.parameters,
                        options.jsonStringAlternative));
    }

    public ApiDoc body(String mediaType, Type value) {
        return body(mediaType, schemas -> schemas.schema(value));
    }

    public ApiDoc body(String mediaType, BodySchema schema) {
        return body(schema)
                .options(
                        new Options(
                                options.tag,
                                options.description,
                                mediaType,
                                options.responseSchema,
                                options.parameters,
                                options.jsonStringAlternative));
    }

    public ApiDoc parameter(
            String name, String in, boolean required, String description, BodySchema schema) {
        var parameters = new ArrayList<>(options.parameters);
        parameters.add(new Parameter(name, in, required, description, schema));
        return options(
                new Options(
                        options.tag,
                        options.description,
                        options.requestMediaType,
                        options.responseSchema,
                        parameters,
                        options.jsonStringAlternative));
    }

    public ApiDoc query(String name, boolean required, String description, Type type) {
        return parameter(name, "query", required, description, s -> s.schema(type));
    }

    public ApiDoc timeRange() {
        return query("startAt", true, "Inclusive start, Unix milliseconds.", Long.class)
                .query("endAt", true, "Inclusive end, Unix milliseconds.", Long.class);
    }

    public ApiDoc nullablePayload() {
        return payload(
                s ->
                        ApiSchemas.nullable(
                                options.responseSchema == null
                                        ? s.schema(responseType)
                                        : options.responseSchema.render(s)));
    }

    public ApiDoc alsoJsonString() {
        return options(
                new Options(
                        options.tag,
                        options.description,
                        options.requestMediaType,
                        options.responseSchema,
                        options.parameters,
                        true));
    }
}
