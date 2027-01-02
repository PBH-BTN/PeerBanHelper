package com.ghostchu.peerbanhelper.databasent.driver.h2;

import com.ghostchu.peerbanhelper.configuration.DatabaseDriverConfig;
import com.ghostchu.peerbanhelper.databasent.DatabaseDriver;
import com.ghostchu.peerbanhelper.databasent.DatabaseType;
import com.ghostchu.peerbanhelper.databasent.driver.common.JsonTypeHandlerForwarder;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class H2ExtensionsTest {
    @Test
    void readsNewArraysAndLegacyQuotedArrays() throws Exception {
        var original = DatabaseDriverConfig.databaseDriver;
        try (var db = DriverManager.getConnection("jdbc:h2:mem:extensions;MODE=MySQL");
             var sql = db.createStatement()) {
            DatabaseDriverConfig.databaseDriver = mock(DatabaseDriver.class);
            when(DatabaseDriverConfig.databaseDriver.getType()).thenReturn(DatabaseType.H2);
            var handler = new JsonTypeHandlerForwarder(List.class);
            sql.execute("CREATE TABLE samples (id INT AUTO_INCREMENT PRIMARY KEY, extensions JSON)");
            try (var insert = db.prepareStatement("INSERT INTO samples(extensions) VALUES (?)")) {
                insert.setString(1, "[\"ut_pex\"]");
                insert.executeUpdate();
                handler.setNonNullParameter(insert, 1, List.of("扩展"), JdbcType.OTHER);
                insert.executeUpdate();
                handler.setNonNullParameter(insert, 1, List.of(), JdbcType.OTHER);
                insert.executeUpdate();
            }
            try (var rows = sql.executeQuery("SELECT extensions FROM samples ORDER BY id")) {
                rows.next();
                assertEquals(List.of("ut_pex"), handler.getResult(rows, 1));
                rows.next();
                assertEquals("[\"扩展\"]", rows.getString(1));
                assertEquals(List.of("扩展"), handler.getResult(rows, 1));
                rows.next();
                assertEquals(List.of(), handler.getResult(rows, 1));
            }
        } finally {
            DatabaseDriverConfig.databaseDriver = original;
        }
    }
}
