package com.ghostchu.peerbanhelper.web.openapi;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Documents a handler; its HTTP method, path and authorization still come from route registration.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface ApiOperation {
    String summary();

    String tag();

    String description() default "";

    int status() default 200;

    ApiDoc.ResponseKind kind() default ApiDoc.ResponseKind.STD_RESP;

    Class<?> response() default Void.class;

    Container container() default Container.SINGLE;

    String mediaType() default "";

    Class<? extends ApiSchemaProvider> responseSchema() default ApiSchemaProvider.None.class;

    boolean nullablePayload() default false;

    Class<?> requestBody() default Void.class;

    String requestMediaType() default "application/json";

    Class<? extends ApiSchemaProvider> requestSchema() default ApiSchemaProvider.None.class;

    ApiDoc.Query[] query() default {};

    boolean timeRange() default false;

    ApiParameter[] parameters() default {};

    ApiError[] errors() default {};

    boolean alsoJsonString() default false;

    enum Container {
        SINGLE,
        LIST,
        PAGE
    }
}
