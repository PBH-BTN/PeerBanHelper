package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.mapping.StatementType;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Intercepts(@Signature(type = Executor.class, method = "query",
        args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}))
public class SQLiteReadInterceptor implements Interceptor {
    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        var statement = (MappedStatement) invocation.getArgs()[0];
        if (!TransactionSynchronizationManager.isSynchronizationActive()
                && !TransactionSynchronizationManager.isActualTransactionActive()
                && statement.getSqlCommandType() == SqlCommandType.SELECT
                && !statement.isDirtySelect() && statement.getStatementType() != StatementType.CALLABLE) {
            // SqlSessionTemplate closes standalone sessions after each call. Set the hint
            // before MyBatis-Plus prepares the first statement (including pagination COUNT).
            var connection = ((Executor) invocation.getTarget()).getTransaction().getConnection();
            if (connection.getAutoCommit()) {
                connection.setReadOnly(true);
            }
        }
        return invocation.proceed();
    }
}
