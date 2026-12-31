package com.ghostchu.peerbanhelper.databasent.driver.common.basic;

import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedTypes;

import java.net.InetAddress;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

@Slf4j
@MappedTypes({InetAddress.class})
public class BasicInetTypeHandler extends BaseTypeHandler<InetAddress> {
    public static final BasicInetTypeHandler INSTANCE = new BasicInetTypeHandler();

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, InetAddress parameter, JdbcType jdbcType) throws SQLException {
        ps.setString(i, parameter.getHostAddress());
    }

    @Override
    public InetAddress getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return parse(rs.getString(columnName));
    }

    @Override
    public InetAddress getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return parse(rs.getString(columnIndex));
    }

    @Override
    public InetAddress getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return parse(cs.getString(columnIndex));
    }

    private static InetAddress parse(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return InetAddress.ofLiteral(value);
    }
}
