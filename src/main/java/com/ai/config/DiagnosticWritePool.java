package com.ai.config;

import com.ai.common.TenantContext;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.sql.SQLException;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.defaults.DefaultSqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransaction;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.stereotype.Component;

/**
 * 快照专用连接池。复用平台 JDBC 身份和 MyBatis 租户插件，不向容器注册第二个主数据源。
 * 仅独立快照事务使用，业务状态、进度登记和通知仍使用原事务管理器。
 * @author ai-cs-platform
 */
@Component
public final class DiagnosticWritePool {
    private static final int ACQUIRE_MS = 300;
    private static final int NETWORK_MS = 1500;
    private final HikariDataSource pool;
    private final SqlSessionFactory factory;

    /** 懒建连接，关闭采集且无补偿任务时不占用 MySQL 会话。 */
    public DiagnosticWritePool(DataSourceProperties database, DiagnosticSettings settings, SqlSessionFactory factory) {
        this.factory = factory;
        pool = database.initializeDataSourceBuilder().type(HikariDataSource.class).build();
        pool.setPoolName("turn-snapshot");
        pool.setMinimumIdle(0);
        pool.setMaximumPoolSize(settings.getWriters());
        pool.setAutoCommit(false);
        pool.setConnectionTimeout(ACQUIRE_MS);
        pool.setInitializationFailTimeout(-1);
        pool.addDataSourceProperty("connectTimeout", NETWORK_MS);
        pool.addDataSourceProperty("socketTimeout", NETWORK_MS);
        pool.setConnectionInitSql("SET SESSION innodb_lock_wait_timeout=1");
    }

    /**
     * 借用独立连接，显式 JDBC 事务不能绑定到调用方的 Spring 业务事务。
     * 仍通过原配置构造执行器，保留动态租户条件和原 SQL 映射。未提交直接关闭即回滚。
     * @return 仓储必须使用 try-with-resources 归还的会话
     * @throws SQLException 借用失败时由上层标记本次写入未确认
     */
    public SqlSession open() throws SQLException {
        if (TenantContext.currentTenantId() == null) {
            throw new IllegalStateException("缺少诊断写入身份");
        }
        var config = factory.getConfiguration();
        var connection = pool.getConnection();
        try {
            return new DefaultSqlSession(config, config.newExecutor(new JdbcTransaction(connection)), false);
        } catch (RuntimeException failure) {
            connection.close();
            throw failure;
        }
    }

    /** 销毁阶段停止借用，未确认的写入由共享进度复核。 */
    @PreDestroy
    public void close() {
        pool.close();
    }
}
