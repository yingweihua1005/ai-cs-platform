package com.ai.mapper;

import com.ai.entity.LongTermMemory;
import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * LongTermMemory 的 MyBatis mapper：只承载单表 CRUD 与 SQL 映射，不含业务语义。
 *
 * <p>业务条件组合（Wrapper 构造、幂等查询等）收在 repository 层，
 * service 只依赖 repository，不直接依赖 mapper（CONSTITUTION §7.1，ArchUnit 门禁校验）。
 *
 * <p><b>V12 并发守卫</b>：所有可能跨越「用户删除」窗口的更新都改成 CAS——
 * WHERE 带 id + status + deleted_at + version，affected rows=0 即视为被并发删除/已推进，
 * 调用方不得再把旧实体写回。这是替代 updateById 全字段覆盖的关键（codex P0-1）。
 *
 * @author ai-cs-platform
 */
@Mapper
public interface LongTermMemoryMapper extends BaseMapper<LongTermMemory> {

    /**
     * 跨租户扫描待补偿的记忆（M2 补偿任务专用，V12 加退避与优先级）。
     *
     * <p><b>刻意绕过租户拦截器</b>（{@code @InterceptorIgnore(tenantLine="true")}）：补偿是平台级
     * 后台维护动作，必须扫描所有租户的 PENDING/FAILED 行；若带租户条件，没有请求身份的后台线程
     * 会一条也扫不到。这是唯一允许绕过的方法，普通业务查询一律走拦截器。
     *
     * <p><b>V12 排序</b>：PENDING 优先于 FAILED；同级按 next_retry_at（NULL 视为最早）+ id 升序。
     * 退避未到期的行不进批次，避免持续失败的早期数据长期占据 100 条额度（codex P1-6）。
     *
     * @param limit 单次扫描上限（有界，防一次拉爆内存）
     * @return 待补偿条目
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT id, tenant_id, user_id, content, status, expires_at, embedding_status, "
            + "embedding_model, embedding_attempts, next_retry_at, version, source_turn_id, "
            + "source_session_id, assertion_type, scope, supersedes_id, content_hash, created_at, updated_at "
            + "FROM long_term_memory WHERE embedding_status IN ('PENDING', 'FAILED') "
            + "AND status = 'ACTIVE' "
            + "AND (next_retry_at IS NULL OR next_retry_at <= NOW()) "
            + "ORDER BY CASE WHEN embedding_status = 'PENDING' THEN 0 ELSE 1 END ASC, "
            + "(next_retry_at IS NULL) DESC, next_retry_at ASC, id ASC LIMIT #{limit}")
    List<LongTermMemory> selectPendingForCompensation(int limit);

    /**
     * CAS 推进向量化状态：仅在「仍是 ACTIVE、未删除、版本未变」时写 DONE/FAILED。
     *
     * <p>生成的 SQL 语义：
     * <pre>{@code
     * UPDATE long_term_memory SET embedding_status=?, embedding_model=?, embedding_attempts=?,
     *   next_retry_at=?, version=version+1, updated_at=NOW()
     * WHERE id=? AND status='ACTIVE' AND deleted_at IS NULL AND version=?
     * }</pre>
     *
     * <p>用户若在 embed 窗口内删除，delete 已把 status 置 DELETED 并把 version+1，本更新 affected=0；
     * 失败路径也走本方法（只写 attempts/next_retry_at/status=FAILED），不回写整条实体。
     *
     * @param id 业务主键
     * @param version 期望版本，冲突时禁止覆盖
     * @param embeddingStatus 向量生成状态
     * @param embeddingModel 向量模型
     * @param embeddingAttempts 已尝试次数
     * @param nextRetryAt 下次重试时间
     * @return 1=推进成功；0=并发删除/版本冲突，调用方不得视为成功
     */
    @Update("UPDATE long_term_memory SET embedding_status = #{embeddingStatus}, "
            + "embedding_model = #{embeddingModel}, embedding_attempts = #{embeddingAttempts}, "
            + "next_retry_at = #{nextRetryAt}, version = version + 1, updated_at = NOW() "
            + "WHERE id = #{id} AND status = 'ACTIVE' AND deleted_at IS NULL AND version = #{version}")
    int casUpdateEmbedding(@Param("id") long id, @Param("version") int version,
                           @Param("embeddingStatus") String embeddingStatus,
                           @Param("embeddingModel") String embeddingModel,
                           @Param("embeddingAttempts") int embeddingAttempts,
                           @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /**
     * CAS 软删：仅当仍处于非 DELETED 且版本匹配时置 DELETED；返回受影响行数。
     *
     * <p>并发两实例删除同一行时，只有一个拿到 affected=1，另一个 0（幂等返回，不重复审计）。
     * @param id 业务主键
     * @param version 期望版本，冲突时禁止覆盖
     * @param now 当前时间
     * @return 实际影响的行数，零表示未命中条件
     */
    @Update("UPDATE long_term_memory SET status = 'DELETED', deleted_at = #{now}, "
            + "version = version + 1, updated_at = NOW() "
            + "WHERE id = #{id} AND status <> 'DELETED' AND version = #{version}")
    int casSoftDelete(@Param("id") long id, @Param("version") int version,
                      @Param("now") LocalDateTime now);

    /**
     * CAS 停用（V12 更正语义，design-context-memory.md §3.2）：仅当仍 ACTIVE 且版本匹配时置 INACTIVE。
     *
     * <p>更正=同义新记忆覆盖旧记忆：旧条物理保留（add-only 审计，不进墓碑、不写删除审计），
     * 只改 status 让回表过滤挡住它。带 version 守卫：并发更正/删除下只有一个生效。
     * ES 派生文档由 service 侧删除，失败也不影响正确性（回表复核 + 全量重建兜底）。
     *
     * @param id 业务主键
     * @param version 期望版本，冲突时禁止覆盖
     * @return 1=停用成功；0=已被并发更正/删除
     */
    @Update("UPDATE long_term_memory SET status = 'INACTIVE', version = version + 1, updated_at = NOW() "
            + "WHERE id = #{id} AND status = 'ACTIVE' AND deleted_at IS NULL AND version = #{version}")
    int casDeactivate(@Param("id") long id, @Param("version") int version);

    /**
     * 人工重放：把 FAILED 行重置为 PENDING，清空退避与失败计数，版本 +1。
     *
     * <p>只动指定租户/用户的 FAILED 行；租户条件由拦截器注入（service 设 TenantContext）。
     *
     * @param userId 记录所属用户
     * @return 重置条数
     */
    @Update("UPDATE long_term_memory SET embedding_status = 'PENDING', embedding_attempts = 0, "
            + "next_retry_at = NULL, version = version + 1, updated_at = NOW() "
            + "WHERE user_id = #{userId} AND status = 'ACTIVE' AND embedding_status = 'FAILED'")
    int resetFailedForReplay(@Param("userId") String userId);

    /**
     * 全量重建 ES 用：跨租户分页扫描 ACTIVE 记忆（@InterceptorIgnore 绕过租户拦截器）。
     *
     * <p>重建是平台级维护动作，必须扫所有租户；用 limit/offset 游标分页，避免一次性拉爆内存。
     *
     * @param limit  每页条数
     * @param offset 起始偏移
     * @return 本页记忆（含向量化所需字段）
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT id, tenant_id, user_id, content, status, expires_at, embedding_status, "
            + "embedding_model, content_hash, version, created_at, updated_at "
            + "FROM long_term_memory WHERE status = 'ACTIVE' "
            + "ORDER BY id ASC LIMIT #{limit} OFFSET #{offset}")
    List<LongTermMemory> selectActivePage(@Param("limit") int limit, @Param("offset") int offset);
}
