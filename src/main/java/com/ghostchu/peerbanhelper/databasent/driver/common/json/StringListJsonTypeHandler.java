package com.ghostchu.peerbanhelper.databasent.driver.common.json;

import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.List;

public class StringListJsonTypeHandler extends AbstractJsonTypeHandler<List<String>> {
    private static final Type LIST_OF_STRING_TYPE = new TypeToken<List<String>>() {
    }.getType();

    public StringListJsonTypeHandler() {
        this(false);
    }

    public StringListJsonTypeHandler(boolean usePgJsonb) {
        super(LIST_OF_STRING_TYPE, usePgJsonb);
    }
}
