package com.ghostchu.peerbanhelper.databasent.driver.common;

import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import com.ghostchu.peerbanhelper.configuration.DatabaseDriverConfig;
import com.ghostchu.peerbanhelper.databasent.DatabaseType;
import com.ghostchu.peerbanhelper.databasent.driver.common.basic.BasicJsonTypeHandler;
import com.ghostchu.peerbanhelper.databasent.driver.postgres.PGJsonbTypeHandler;
import com.ghostchu.peerbanhelper.util.json.JsonUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedTypes;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

@Slf4j
@MappedTypes({Object.class})
public class JsonTypeHandlerForwarder extends JacksonTypeHandler {

    private volatile JacksonTypeHandler typeHandler;

    public JsonTypeHandlerForwarder(Class<?> type) {
        super(type);
    }

    public JsonTypeHandlerForwarder(Class<?> type, Field field) {
        super(type, field);
    }

    public void prepareTypeHandler() {
        if (typeHandler == null) {
            if (DatabaseDriverConfig.databaseDriver.getType() == DatabaseType.POSTGRES) {
                typeHandler = new PGJsonbTypeHandler(type);
            } else {
                typeHandler = new BasicJsonTypeHandler(type);
            }
        }
    }

    @Override
    public Object parse(String json) {
        prepareTypeHandler();
        // Older H2 writes via setString stored the serialized list as a JSON string.
        if (DatabaseDriverConfig.databaseDriver.getType() == DatabaseType.H2
                && List.class.isAssignableFrom(type) && json != null && json.startsWith("\"")) {
            json = JsonUtil.standard().fromJson(json, String.class);
        }
        return typeHandler.parse(json);
    }

    @Override
    public String toJson(Object obj) {
        prepareTypeHandler();
        return typeHandler.toJson(obj);
    }


    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, Object parameter, JdbcType jdbcType) throws SQLException {
        prepareTypeHandler();
        if (DatabaseDriverConfig.databaseDriver.getType() == DatabaseType.H2 && parameter instanceof List<?>) {
            ps.setBytes(i, typeHandler.toJson(parameter).getBytes(StandardCharsets.UTF_8));
            return;
        }
        typeHandler.setNonNullParameter(ps, i, parameter, jdbcType);
    }
}
