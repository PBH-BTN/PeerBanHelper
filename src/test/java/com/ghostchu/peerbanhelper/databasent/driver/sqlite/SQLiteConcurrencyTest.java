package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ghostchu.peerbanhelper.configuration.DatabaseDriverConfig;
import com.ghostchu.peerbanhelper.configuration.SentryMyBatisInterceptor;
import com.ghostchu.peerbanhelper.databasent.mapper.java.MetadataMapper;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.MetadataServiceImpl;
import com.ghostchu.peerbanhelper.databasent.table.MetadataEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class SQLiteConcurrencyTest {
    @TempDir Path directory;

    private static class Records extends MetadataServiceImpl {
        Records(TransactionTemplate tx, MetadataMapper mapper) {
            super(tx);
            baseMapper = mapper;
        }
    }

    @Test
    void singleConnectionFallback() throws Exception {
        var driver = new SQLiteDatabaseDriver(directory.toFile(), 0);
        try {
            var config = new DatabaseDriverConfig();
            var factory = config.sqlSessionFactory(config.mybatisPlusInterceptor(driver), new SentryMyBatisInterceptor(), driver);
            factory.getConfiguration().addMapper(MetadataMapper.class);
            var mapper = new SqlSessionTemplate(factory).getMapper(MetadataMapper.class);
            new JdbcTemplate(driver.getDataSource()).execute("CREATE TABLE metadata(k TEXT PRIMARY KEY, v TEXT)");
            mapper.insert(new MetadataEntity("key", "value"));
            assertEquals("value", mapper.selectById("key").getValue());
        } finally {
            driver.close();
        }
    }

    @Test
    void concurrentCleanup() throws Exception {
        var driver = new SQLiteDatabaseDriver(directory.toFile(), 4);
        try (var workers = Executors.newFixedThreadPool(6)) {
            var config = new DatabaseDriverConfig();
            var manager = config.transactionManager(driver);
            var read = config.readOnlyTransactionTemplate(manager);
            var write = config.transactionTemplate(manager);
            var jdbc = new JdbcTemplate(driver.getDataSource());
            assertEquals("wal", jdbc.queryForObject("PRAGMA journal_mode", String.class));
            jdbc.execute("CREATE TABLE metadata(k TEXT PRIMARY KEY, v TEXT)");
            var factory = config.sqlSessionFactory(config.mybatisPlusInterceptor(driver), new SentryMyBatisInterceptor(), driver);
            factory.getConfiguration().addMapper(MetadataMapper.class);
            var mapper = new SqlSessionTemplate(factory).getMapper(MetadataMapper.class);
            var records = new Records(write, mapper);
            records.set("current", "committed");

            write.executeWithoutResult(status -> {
                assertEquals("committed", records.get("current"));
                // A second handle must not get the write lock between SELECT and UPDATE.
                var conflict = assertThrows(SQLException.class, () -> {
                    try (var other = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("peerbanhelper-nt.db"));
                         var statement = other.createStatement()) {
                        statement.execute("PRAGMA busy_timeout=0");
                        statement.execute("BEGIN IMMEDIATE");
                    }
                });
                assertEquals(5, conflict.getErrorCode()); // SQLITE_BUSY
                records.set("current", "pending");
                assertEquals("pending", records.get("current"));
                var concurrent = workers.submit(() -> {
                    assertEquals("committed", records.get("current"));
                    assertEquals(1, mapper.selectPage(new Page<>(1, 10), null).getTotal());
                    read.executeWithoutResult(_ -> assertEquals("committed", records.get("current")));
                });
                assertDoesNotThrow(() -> concurrent.get(5, TimeUnit.SECONDS));
                status.setRollbackOnly();
            });
            assertEquals("committed", records.get("current"));
            assertThrows(org.springframework.dao.DataAccessException.class,
                    () -> read.executeWithoutResult(_ -> jdbc.update("DELETE FROM metadata")));

            jdbc.execute("""
                    WITH RECURSIVE seq(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM seq WHERE i<100000)
                    INSERT INTO metadata SELECT printf('old%06d',i), hex(zeroblob(64)) FROM seq
                    """);
            var running = new AtomicBoolean(true);
            var ready = new CountDownLatch(6);
            var begin = new CountDownLatch(1);
            var results = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 6; i++) {
                int id = i;
                results.add(workers.submit(() -> {
                    int count = 0;
                    long max = 0;
                    ready.countDown();
                    begin.await();
                    while (running.get()) {
                        long start = System.nanoTime();
                        if (id < 4) assertEquals("committed", records.get("current"));
                        else assertTrue(records.set("writer" + id, Integer.toString(count)));
                        max = Math.max(max, System.nanoTime() - start);
                        if (running.get()) count++;
                    }
                    System.out.printf("worker %d operations %d max %.1f ms%n", id, count, max / 1e6);
                    return count;
                }));
            }
            try {
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                long start = System.nanoTime();
                begin.countDown();
                assertEquals(100000, records.splitBatchDelete(new QueryWrapper<MetadataEntity>()
                        .select("k").ge("k", "old").lt("k", "p")));
                System.out.printf("cleanup %.1f ms%n", (System.nanoTime() - start) / 1e6);
            } finally {
                running.set(false);
                begin.countDown();
            }
            for (var result : results) assertTrue(result.get() > 1);
            assertEquals(3, mapper.selectCount(null));
        } finally {
            driver.close();
        }
    }
}
