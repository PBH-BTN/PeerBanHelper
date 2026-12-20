package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.cache.CacheKey;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.*;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.springframework.core.ResolvableType;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Intercepts({
        @Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class}),
        @Signature(type = Executor.class, method = "query", args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}),
        @Signature(type = Executor.class, method = "query", args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class, CacheKey.class, BoundSql.class}),
        @Signature(type = Executor.class, method = "queryCursor", args = {MappedStatement.class, Object.class, RowBounds.class})
})
public final class SQLiteRoutingInterceptor implements Interceptor {
    private final SQLiteRoutingDataSource dataSource;
    private final Map<String, SQLiteDatabaseFile> routes = new ConcurrentHashMap<>();

    public SQLiteRoutingInterceptor(SQLiteRoutingDataSource dataSource) {
        this.dataSource = dataSource;
    }

    public void register(Configuration configuration) {
        for (var mapper : configuration.getMapperRegistry().getMappers()) {
            var entity = ResolvableType.forClass(mapper).as(BaseMapper.class).getGeneric(0).resolve();
            if (entity != null) routes.put(mapper.getName(), SQLiteDatabaseFile.of(entity));
        }
    }

    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        String id = ((MappedStatement) invocation.getArgs()[0]).getId();
        // A mapper without XML can be registered by Spring after the factory is built.
        String namespace = id.substring(0, id.lastIndexOf('.'));
        if (!routes.containsKey(namespace)) register(((MappedStatement) invocation.getArgs()[0]).getConfiguration());
        var target = routes.getOrDefault(namespace, SQLiteDatabaseFile.MAIN);
        return dataSource.select(target).call(invocation::proceed);
    }
}
