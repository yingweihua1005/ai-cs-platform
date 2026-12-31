package com.ai.repository;

import com.ai.common.TenantContext;
import com.ai.config.DiagnosticSettings;
import com.ai.config.DiagnosticWritePool;
import com.ai.diagnostic.TurnTrace;
import com.ai.mapper.CompletionMapper;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

/**
 * AT-TR-09 仅手工在停掉后台领取者的本机隔离库执行。
 * 从已封存的真实轮次复制独立执行代次，不使用原轮次做故障注入。
 * @author ai-cs-platform
 */
class DiagnosticRecoveryIT {
    /** 两个领取者竞争同一进度，旧事务即使已经插入明细也必须整体回滚。 */
    @Test
    void AT_TR_09_rejectStaleWriterAfterClaim() throws Exception {
        String url = System.getenv("AICS_IT_DB_URL");
        assertTrue(url != null && url.matches("jdbc:mysql://(localhost|127\\.0\\.0\\.1):3306/aics_trace_[a-z0-9_]+(\\?.*)?"));
        long source = Long.parseLong(System.getenv("AICS_TRACE_SOURCE"));
        var database = new DataSourceProperties();
        database.setUrl(url);
        database.setUsername(System.getenv("AICS_IT_DB_USER"));
        database.setPassword(System.getenv("AICS_IT_DB_PASSWORD"));
        database.afterPropertiesSet();
        try (var ctx = new AnnotationConfigApplicationContext(TurnRepositoryCasTest.Ctx.class,
                TurnRepository.class, TurnEventRepository.class)) {
            var sql = new JdbcTemplate(ctx.getBean(javax.sql.DataSource.class));
            var row = sql.queryForMap("""
                    SELECT tenant_id,user_id,total_ms,detail_json,user_message_masked,answer_masked
                    FROM turn_diagnostic WHERE turn_id=? AND timing_valid=1 AND schema_version=2
                    """, source);
            long tenant = ((Number)row.get("tenant_id")).longValue();
            String user = row.get("user_id").toString();
            TenantContext.set(tenant, user);
            var turns = ctx.getBean(TurnRepository.class);
            var copy = turns.getById(source);
            assertEquals("SUCCEEDED", copy.getStatus());
            copy.setId(null);
            copy.setIdempotencyKey(UUID.randomUUID().toString());
            copy.setExecutionId(UUID.randomUUID().toString());
            var pool = new DiagnosticWritePool(database, new DiagnosticSettings(), ctx.getBean(SqlSessionFactory.class));
            try {
                var progress = new CompletionRepository(ctx.getBean(CompletionMapper.class), pool,
                        ctx.getBean(TurnEventRepository.class), turns, new com.ai.config.AiCsProperties());
                assertTrue(turns.save(copy));
                long id = copy.getId();
                try {
                    var query = ctx.getBean(com.ai.mapper.DiagnosticQueryMapper.class);
                    assertEquals("MISSING", query.detail(tenant, user, id).getAvailability());
                    assertThrows(IllegalStateException.class, () -> progress.register(id, UUID.randomUUID().toString(), true));
                    progress.register(id, copy.getExecutionId(), true);
                    assertEquals("PENDING", query.detail(tenant, user, id).getAvailability());
                    assertEquals(1, sql.update("UPDATE turn_completion SET retry_at=NOW() WHERE turn_id=?", id));
                    try (var workers = Executors.newFixedThreadPool(2)) {
                        var first = workers.submit(() -> claim(progress, id, tenant, user));
                        var second = workers.submit(() -> claim(progress, id, tenant, user));
                        assertEquals(1L, first.get() + second.get());
                    }
                    var original = new TurnTrace.Snapshot(((Number)row.get("total_ms")).longValue(),
                            (String)row.get("detail_json"), (String)row.get("user_message_masked"),
                            (String)row.get("answer_masked"));
                    assertThrows(IllegalStateException.class, () -> progress.save(id, 0, original, 14));
                    assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM turn_diagnostic WHERE turn_id=?", Integer.class, id));
                    // 将本副本的下次重投提前到数据库当前时间，耗尽由真实领取 SQL 计数。
                    for (long expected = 2; expected <= 6; expected++) {
                        assertEquals(1, sql.update("UPDATE turn_completion SET retry_at=NOW() WHERE turn_id=?", id));
                        assertEquals(expected, progress.claim(id));
                    }
                    assertEquals("WRITE_FAILED", query.detail(tenant, user, id).getAvailability());
                    assertEquals(0L, progress.claim(id));
                    assertTrue(progress.save(id, 6, TurnTrace.recoverySnapshot(), 14));
                    assertEquals(0L, progress.claim(id));
                    assertEquals("RECOVERED", sql.queryForObject("""
                            SELECT c.snapshot_state FROM turn_completion c JOIN turn_diagnostic d ON d.turn_id=c.turn_id
                            WHERE c.turn_id=? AND d.timing_valid=0 AND c.claim_version=6 AND c.attempts=6
                            """, String.class, id));
                    assertEquals(copy.getTotalTokens(), turns.getById(id).getTotalTokens());
                    assertEquals("RECOVERED", query.detail(tenant, user, id).getAvailability());
                    // AT-DQ-05 仅对临时副本提前过期并移除明细，旧的进度不能让查询误报仍可用。
                    sql.update("UPDATE turn_diagnostic SET expires_at=NOW() WHERE turn_id=?", id);
                    var expired = query.detail(tenant, user, id);
                    assertEquals("EXPIRED", expired.getAvailability());
                    assertNull(expired.getStored());
                    sql.update("DELETE FROM turn_diagnostic WHERE turn_id=?", id);
                    assertEquals("MISSING", query.detail(tenant, user, id).getAvailability());
                } finally {
                    sql.update("DELETE FROM turn_diagnostic WHERE turn_id=?", id);
                    sql.update("DELETE FROM turn_completion WHERE turn_id=?", id);
                    turns.removeById(id);
                }
            } finally {
                pool.close();
            }
        } finally {
            TenantContext.clear();
        }
    }

    /** 每个线程独立安装并清理测试主体，使用真实 MySQL 连接与租户插件。 */
    private long claim(CompletionRepository progress, long id, long tenant, String user) {
        TenantContext.set(tenant, user);
        try {
            return progress.claim(id);
        } finally {
            TenantContext.clear();
        }
    }
}
