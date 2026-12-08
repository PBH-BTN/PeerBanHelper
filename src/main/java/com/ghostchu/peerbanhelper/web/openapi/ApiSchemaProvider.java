package com.ghostchu.peerbanhelper.web.openapi;

import com.google.gson.JsonObject;

/**
 * Supplies a schema which cannot be expressed by a DTO class. Implementations need a no-arg
 * constructor.
 */
@FunctionalInterface
public interface ApiSchemaProvider {
    JsonObject schema(SchemaGenerator schemas);

    /** Annotation sentinel, never instantiated. */
    final class None implements ApiSchemaProvider {
        private None() {}

        @Override
        public JsonObject schema(SchemaGenerator schemas) {
            throw new UnsupportedOperationException("No schema provider selected");
        }
    }
}
