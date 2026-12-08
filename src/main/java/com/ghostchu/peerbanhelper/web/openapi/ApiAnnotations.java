package com.ghostchu.peerbanhelper.web.openapi;

import java.io.Serializable;
import java.lang.invoke.MethodType;
import java.lang.invoke.SerializedLambda;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Locale;

/**
 * Resolves metadata once at registration. Does not serialize handlers or retain their class
 * loaders.
 */
public final class ApiAnnotations {
    private ApiAnnotations() {}

    static ApiDoc resolve(Serializable reference) {
        try {
            Method replacement = reference.getClass().getDeclaredMethod("writeReplace");
            if (!replacement.trySetAccessible())
                throw new IllegalArgumentException("Cannot inspect method reference");
            if (!(replacement.invoke(reference) instanceof SerializedLambda lambda)) {
                throw new IllegalArgumentException("Expected a serializable method reference");
            }
            ClassLoader loader = reference.getClass().getClassLoader();
            Class<?> owner = Class.forName(lambda.getImplClass().replace('/', '.'), false, loader);
            var signature =
                    MethodType.fromMethodDescriptorString(lambda.getImplMethodSignature(), loader);
            Method method =
                    owner.getDeclaredMethod(lambda.getImplMethodName(), signature.parameterArray());
            if (method.isSynthetic()) {
                throw new IllegalArgumentException(
                        "Lambda expressions need an explicit ApiDoc; use a direct reference to an"
                            + " @ApiOperation method");
            }
            if (method.getReturnType() != signature.returnType()) {
                throw new IllegalArgumentException(
                        "Method reference signature does not match " + method);
            }
            return read(method);
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException(
                    "Cannot resolve API handler. Use a direct Java method reference or pass an"
                        + " explicit ApiDoc",
                    e);
        }
    }

    public static ApiDoc read(Method method) {
        var annotation = method.getAnnotation(ApiOperation.class);
        if (annotation == null)
            throw new IllegalArgumentException("Missing @ApiOperation on " + method);
        try {
            if (annotation.summary().isBlank() || annotation.tag().isBlank()) {
                throw new IllegalArgumentException("summary and tag must not be blank");
            }
            if (annotation.status() < 100 || annotation.status() > 599) {
                throw new IllegalArgumentException("Invalid HTTP response status");
            }
            if (!annotation.mediaType().isEmpty()
                    && annotation.kind() != ApiDoc.ResponseKind.RAW
                    && annotation.kind() != ApiDoc.ResponseKind.ATTACHMENT) {
                throw new IllegalArgumentException(
                        "mediaType applies to RAW and ATTACHMENT responses");
            }
            if (annotation.requestBody() != Void.class
                    && annotation.requestSchema() != ApiSchemaProvider.None.class) {
                throw new IllegalArgumentException("Choose requestBody or requestSchema, not both");
            }
            if (annotation.responseSchema() != ApiSchemaProvider.None.class
                    && annotation.container() != ApiOperation.Container.SINGLE) {
                throw new IllegalArgumentException(
                        "responseSchema describes the complete payload and cannot use a container");
            }
            if (annotation.container() != ApiOperation.Container.SINGLE
                    && annotation.kind() != ApiDoc.ResponseKind.STD_RESP) {
                throw new IllegalArgumentException("LIST and PAGE containers require STD_RESP");
            }
            ApiDoc doc =
                    switch (annotation.kind()) {
                        case STD_RESP ->
                                switch (annotation.container()) {
                                    case SINGLE ->
                                            ApiDoc.json(
                                                    annotation.summary(), annotation.response());
                                    case LIST ->
                                            ApiDoc.list(
                                                    annotation.summary(), annotation.response());
                                    case PAGE ->
                                            ApiDoc.paged(
                                                    annotation.summary(), annotation.response());
                                };
                        case EVENTS -> ApiDoc.events(annotation.summary(), annotation.response());
                        case RAW ->
                                ApiDoc.raw(
                                        annotation.summary(),
                                        mediaType(annotation, "application/json"),
                                        annotation.response());
                        case ATTACHMENT ->
                                ApiDoc.attachment(
                                        annotation.summary(),
                                        mediaType(annotation, "application/octet-stream"));
                        case EMPTY -> ApiDoc.empty(annotation.summary(), annotation.status());
                    };
            doc = doc.status(annotation.status()).tag(annotation.tag()).query(annotation.query());
            if (!annotation.description().isEmpty())
                doc = doc.description(annotation.description());
            if (annotation.requestSchema() != ApiSchemaProvider.None.class) {
                doc = doc.body(annotation.requestMediaType(), provider(annotation.requestSchema()));
            } else if (annotation.requestBody() != Void.class) {
                doc = doc.body(annotation.requestMediaType(), annotation.requestBody());
            }
            if (annotation.responseSchema() != ApiSchemaProvider.None.class)
                doc = doc.payload(provider(annotation.responseSchema()));
            if (annotation.nullablePayload()) doc = doc.nullablePayload();
            if (annotation.timeRange()) doc = doc.timeRange();
            for (var parameter : annotation.parameters()) {
                if (parameter.in() == ApiParameter.Location.PATH && !parameter.required()) {
                    throw new IllegalArgumentException(
                            "Path parameter must be required: " + parameter.name());
                }
                if (parameter.allowedValues().length > 0
                        && parameter.schema() != ApiSchemaProvider.None.class) {
                    throw new IllegalArgumentException(
                            "Choose allowedValues or schema for " + parameter.name());
                }
                ApiDoc.BodySchema schema =
                        parameter.schema() != ApiSchemaProvider.None.class
                                ? provider(parameter.schema())
                                : parameter.allowedValues().length > 0
                                        ? s -> ApiSchemas.enumeration(parameter.allowedValues())
                                        : s -> s.schema(parameter.type());
                doc =
                        doc.parameter(
                                parameter.name(),
                                parameter.in().name().toLowerCase(Locale.ROOT),
                                parameter.required(),
                                parameter.description(),
                                schema);
            }
            doc =
                    doc.errors(
                            Arrays.stream(annotation.errors())
                                    .map(
                                            error ->
                                                    new ApiDoc.ErrorResponse(
                                                            error.status(),
                                                            error.description(),
                                                            error.emptyBody()
                                                                    ? null
                                                                    : error.payload()))
                                    .toArray(ApiDoc.ErrorResponse[]::new));
            if (annotation.alsoJsonString()) doc = doc.alsoJsonString();
            return doc;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Invalid @ApiOperation on " + method + ": " + e.getMessage(), e);
        }
    }

    private static String mediaType(ApiOperation annotation, String fallback) {
        return annotation.mediaType().isEmpty() ? fallback : annotation.mediaType();
    }

    private static ApiDoc.BodySchema provider(Class<? extends ApiSchemaProvider> type) {
        try {
            var constructor = type.getDeclaredConstructor();
            if (!constructor.trySetAccessible())
                throw new IllegalArgumentException(
                        "Cannot access schema provider " + type.getName());
            var instance = constructor.newInstance();
            return instance::schema;
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException(
                    "Schema provider needs an accessible no-arg constructor: " + type.getName(), e);
        }
    }
}
