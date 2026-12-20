package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;

import static com.ghostchu.peerbanhelper.databasent.driver.sqlite.SQLiteDatabaseFile.MAIN;

@Slf4j
@RequiredArgsConstructor
final class SQLiteFileTransfer {
    private final SQLiteDatabaseManager manager;
    private final SQLiteDatabaseFile file;
    private final String step;
    private final List<String> tables;

    void run() throws Exception {
        try {
            transfer();
        } catch (SQLException | RuntimeException e) {
            throw new SQLException("SQLite migration " + step + " to " + manager.path(file) + " failed: " + e.getMessage(), e);
        }
    }

    private void transfer() throws Exception {
        var script = new ClassPathResource("db/migration/sqlite/transfer/" + step + "__move_" + file.directory + ".sql");
        String sql = script.getContentAsString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sql.getBytes(StandardCharsets.UTF_8)));
        // Only a confirmed absence permits creation. An inaccessible path or broken symlink must fail closed.
        boolean missing = Files.notExists(manager.path(file), LinkOption.NOFOLLOW_LINKS);
        require(missing || Files.isRegularFile(manager.path(file)), "Not an accessible database file");
        String filter = " WHERE file_name='" + file.filename + "'";
        try (var main = manager.open(MAIN)) {
            var pair = scalar(main, "SELECT pair_id FROM pbh_file_split_state" + filter);
            var state = scalar(main, "SELECT state FROM pbh_file_split_state" + filter);
            if ("complete".equals(state)) {
                for (var table : tables) require(!hasTable(main, table), "Duplicate table in main: " + table);
                if (missing) rebuild(pair, checksum);
                try (var target = manager.open(file)) {
                    require(checksum.equals(receipt(target, pair)), "Missing or changed transfer receipt");
                }
                return;
            }
            for (var table : tables) require(hasTable(main, table), "Missing source table: " + table);
            if ("pending".equals(state)) {
                require(missing, "Refusing to overwrite existing split file");
                execute(main, "UPDATE pbh_file_split_state SET state='creating'" + filter);
            } else {
                require("creating".equals(state), "Unknown split state");
            }
            if (!missing) {
                try (var target = manager.open(file)) {
                    require(hasTable(target, "flyway_schema_history") || "0".equals(scalar(target,
                            "SELECT count(*) FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'")), "Unrecognized transfer database");
                }
            }
            manager.migrate(file, "1", missing);
            try (var target = manager.open(file)) {
                if ("0".equals(scalar(target, "SELECT count(*) FROM pbh_transfer"))) {
                    require("1".equals(scalar(target, "SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1")),
                            "Unexpected transfer import schema");
                    requireEmpty(target);
                    try (var insert = target.prepareStatement("INSERT INTO pbh_transfer(step, pair_id) VALUES ('" + step + "', ?)")) {
                        insert.setString(1, pair);
                        insert.executeUpdate();
                    }
                }
                String recorded = receipt(target, pair);
                if (recorded == null) {
                    requireEmpty(target);
                    copy(target, checksum, script);
                } else {
                    require(checksum.equals(recorded), "transfer checksum mismatch");
                }
            }

            // WAL guarantees atomicity per file. Reopen and verify the durable copy before touching the source.
            try (var target = manager.open(file)) {
                require(checksum.equals(receipt(target, pair)), "transfer receipt not committed");
                attachSource(target);
                verify(target);
            }
            main.setAutoCommit(false);
            try {
                for (var table : tables) execute(main, "DROP TABLE " + table);
                execute(main, "UPDATE pbh_file_split_state SET state='complete'" + filter);
                main.commit();
            } catch (SQLException e) {
                main.rollback();
                throw e;
            }
        }
    }

    private void rebuild(String pair, String checksum) throws IOException, SQLException {
        var path = manager.path(file);
        log.warn("Missing SQLite database {}. Rebuilding empty tables {}. Previous records cannot be restored automatically.", path, tables);
        // Publish only a fully migrated, paired file. An interruption before the move is safe to retry.
        var staging = Files.createTempDirectory(path.getParent(), file.filename + ".rebuild-");
        try (var replacement = new SQLiteDatabaseManager(staging)) {
            replacement.migrate(file, null, true);
            try (var target = replacement.open(file)) {
                requireEmpty(target);
                try (var insert = target.prepareStatement("INSERT INTO pbh_transfer(step, pair_id, checksum) VALUES (?, ?, ?)")) {
                    insert.setString(1, step);
                    insert.setString(2, pair);
                    insert.setString(3, checksum);
                    insert.executeUpdate();
                }
                require("delete".equalsIgnoreCase(scalar(target, "PRAGMA journal_mode=DELETE")), "Failed to consolidate rebuilt database");
            }
            // Never replay a previous database's WAL or rollback journal against the new file.
            boolean archived = false;
            for (String suffix : List.of("-wal", "-shm", "-journal")) {
                var sidecar = path.resolveSibling(file.filename + suffix);
                if (Files.notExists(sidecar, LinkOption.NOFOLLOW_LINKS)) continue;
                require(Files.isRegularFile(sidecar, LinkOption.NOFOLLOW_LINKS), "Unexpected SQLite sidecar: " + sidecar);
                Files.move(sidecar, staging.resolve("old-" + sidecar.getFileName()));
                archived = true;
            }
            Files.move(replacement.path(file), path);
            if (archived) log.warn("Preserved orphaned SQLite journal files in {}", staging);
            else Files.delete(staging);
        }
    }

    private void attachSource(Connection target) throws SQLException {
        try (var attach = target.prepareStatement("ATTACH DATABASE ? AS src")) {
            attach.setString(1, manager.path(MAIN).toUri() + "?mode=ro");
            attach.execute();
        }
    }

    private void copy(Connection target, String checksum, ClassPathResource script) throws SQLException {
        attachSource(target);
        target.setAutoCommit(false);
        try {
            ScriptUtils.executeSqlScript(target, script);
            verify(target);
            try (var update = target.prepareStatement("UPDATE pbh_transfer SET checksum=? WHERE step='" + step + "'")) {
                update.setString(1, checksum);
                require(update.executeUpdate() == 1, "Missing transfer row");
            }
            target.commit();
        } catch (SQLException | RuntimeException e) {
            target.rollback();
            throw e;
        }
    }

    private String receipt(Connection target, String pair) throws SQLException {
        require(pair.equals(scalar(target, "SELECT pair_id FROM pbh_transfer WHERE step='" + step + "'")), "split file belongs to another database");
        return scalar(target, "SELECT checksum FROM pbh_transfer WHERE step='" + step + "'");
    }

    private void requireEmpty(Connection target) throws SQLException {
        for (String table : tables) {
            require("0".equals(scalar(target, "SELECT EXISTS(SELECT 1 FROM " + table + ")")), "Nonempty transfer target: " + table);
        }
    }

    private void verify(Connection target) throws SQLException {
        for (String table : tables) {
            String count = scalar(target, "SELECT count(*) FROM main." + table);
            require(count.equals(scalar(target, "SELECT count(*) FROM src." + table)), "Row count mismatch: " + table);
            for (String direction : List.of("main", "src")) {
                String other = direction.equals("main") ? "src" : "main";
                require("0".equals(scalar(target, "SELECT EXISTS(SELECT * FROM " + direction + "." + table
                        + " EXCEPT SELECT * FROM " + other + "." + table + ")")), "Data mismatch: " + table);
            }
            String sequence = "SELECT coalesce(max(seq), 0) FROM %s.sqlite_sequence WHERE name='" + table + "'";
            require(scalar(target, sequence.formatted("src")).equals(scalar(target, sequence.formatted("main"))), "Sequence mismatch: " + table);
            String indexes = "SELECT name, [unique] FROM pragma_index_list('" + table + "', '%s')";
            require("0".equals(scalar(target, "SELECT EXISTS(" + indexes.formatted("src") + " EXCEPT "
                    + indexes.formatted("main") + ")")), "Missing index: " + table);
            log.info("Verified SQLite transfer of {} rows in {}", count, table);
        }
        require("ok".equals(scalar(target, "PRAGMA main.integrity_check")), "transfer integrity check failed");
    }

    static boolean hasTable(Connection connection, String table) throws SQLException {
        return "1".equals(scalar(connection, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='" + table + "'"));
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String scalar(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            require(rows.next(), "No result: " + sql);
            return rows.getString(1);
        }
    }

    private static void require(boolean valid, String message) throws SQLException {
        if (!valid) throw new SQLException(message);
    }
}
