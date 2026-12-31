package com.ghostchu.peerbanhelper.databasent.driver.common.json;

import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.Map;

public class StringObjectMapJsonTypeHandler extends AbstractJsonTypeHandler<Map<String, Object>> {
    private static final Type MAP_OF_STRING_OBJECT_TYPE = new TypeToken<Map<String, Object>>() {
    }.getType();

    public StringObjectMapJsonTypeHandler() {
        super(MAP_OF_STRING_OBJECT_TYPE, false);
    }
}
