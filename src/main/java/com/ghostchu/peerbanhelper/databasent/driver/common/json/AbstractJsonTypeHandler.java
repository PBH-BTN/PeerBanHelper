package com.ghostchu.peerbanhelper.databasent.driver.common.json;

import com.ghostchu.peerbanhelper.util.json.JsonUtil;
import com.google.gson.JsonSyntaxException;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.postgresql.util.PGobject;

import java.lang.reflect.Type;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

@Slf4j
public abstract class AbstractJsonTypeHandler<T> extends BaseTypeHandler<T> {
    private final Type targetType;
    private final boolean usePgJsonb;

    protected AbstractJsonTypeHandler(Type targetType, boolean usePgJsonb) {
        this.targetType = targetType;
        this.usePgJsonb = usePgJsonb;
    }

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, T parameter, JdbcType jdbcType) throws SQLException {
        String json = JsonUtil.standard().toJson(parameter);
        if (usePgJsonb) {
            PGobject jsonObject = new PGobject();
            jsonObject.setType("jsonb");
            jsonObject.setValue(json);
            ps.setObject(i, jsonObject);
        } else {
            ps.setString(i, json);
        }
    }

    @Override
    public T getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return parse(rs.getString(columnName));
    }

    @Override
    public T getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return parse(rs.getString(columnIndex));
    }

    @Override
    public T getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return parse(cs.getString(columnIndex));
    }

    protected T parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            String candidate = json;
            if (!usePgJsonb && targetType != String.class) {
                String trimmed = json.trim();
                if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                    candidate = JsonUtil.standard().fromJson(trimmed, String.class);
                }
            }
            return JsonUtil.standard().fromJson(candidate, targetType);
        } catch (JsonSyntaxException e) {
            log.error("deserialize json: {} to {} error ", json, targetType, e);
            throw new RuntimeException(e);
        }
    }
}
