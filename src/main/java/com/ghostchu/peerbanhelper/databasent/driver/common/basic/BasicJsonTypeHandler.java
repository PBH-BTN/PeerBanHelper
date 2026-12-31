package com.ghostchu.peerbanhelper.databasent.driver.common.basic;

import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import com.ghostchu.peerbanhelper.util.json.JsonUtil;
import com.google.gson.JsonSyntaxException;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.type.MappedTypes;

import java.lang.reflect.Field;

@Slf4j
@MappedTypes({Object.class})
public class BasicJsonTypeHandler extends JacksonTypeHandler {

    public BasicJsonTypeHandler(Class<?> type) {
        super(type);
    }

    public BasicJsonTypeHandler(Class<?> type, Field field) {
        super(type, field);
    }

    @Override
    public Object parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            String candidate = json;
            if (type != String.class) {
                String trimmed = json.trim();
                if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                    candidate = JsonUtil.standard().fromJson(trimmed, String.class);
                }
            }
            return JsonUtil.standard().fromJson(candidate, type);
        } catch (JsonSyntaxException e) {
            log.error("deserialize json: {} to {} error ", json, type, e);
            throw new RuntimeException(e);
        }
    }

    @Override
    public String toJson(Object obj) {
        try {
            return JsonUtil.standard().toJson(obj);
        } catch (JsonSyntaxException e) {
            log.error("serialize {} to json error ", obj, e);
            throw new RuntimeException(e);
        }
    }

//
//    @Override
//    public void setNonNullParameter(PreparedStatement ps, int i, Object parameter, JdbcType jdbcType) throws SQLException {
//        if (ps != null) {
//            ps.setObject(i,parameter);
//        }
//    }
}