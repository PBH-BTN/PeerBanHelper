package com.ghostchu.peerbanhelper.web.openapi;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target({})
public @interface ApiError {
    int status();

    String description();

    Class<?> payload() default Void.class;

    boolean emptyBody() default false;
}
