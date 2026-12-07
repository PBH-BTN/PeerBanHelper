package com.ghostchu.peerbanhelper.web.openapi;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target({})
public @interface ApiParameter {
    String name();

    Location in() default Location.QUERY;

    boolean required() default false;

    String description();

    Class<?> type() default String.class;

    String[] allowedValues() default {};

    Class<? extends ApiSchemaProvider> schema() default ApiSchemaProvider.None.class;

    enum Location {
        QUERY,
        PATH,
        HEADER,
        COOKIE
    }
}
