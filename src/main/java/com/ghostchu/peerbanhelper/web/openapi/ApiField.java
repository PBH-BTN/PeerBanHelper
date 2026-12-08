package com.ghostchu.peerbanhelper.web.openapi;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT})
public @interface ApiField {
    String value();

    boolean required() default false;

    boolean nullable() default false;

    int minLength() default -1;

    Value[] values() default {};

    @Target({})
    @Retention(RetentionPolicy.RUNTIME)
    @interface Value {
        String value();

        String description();
    }
}
