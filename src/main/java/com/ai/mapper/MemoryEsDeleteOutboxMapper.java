package com.ai.mapper;

import com.ai.entity.MemoryEsDeleteOutbox;
import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * ES 删除重试队列的 mapper（V12）：跨租户扫描 + 状态推进。
 *
 * <p>与补偿任务同理，扫描刻意绕过租户拦截器（后台维护动作，无请求身份）；
 * 队列任务本身带 tenant_id/user_id，执行删除时自行设置 TenantContext。
 *
 * @author ai-cs-platform
 */
@Mapper
public interface MemoryEsDeleteOutboxMapper extends BaseMapper<MemoryEsDeleteOutbox> {

    /**
     * 扫描到期任务（PENDING + next_retry_at 到期或为空），有界。
     * @param limit 扫描数量上限
     * @return 按主键排序的到期任务
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT id, tenant_id, user_id, memory_id, status, attempts, next_retry_at, "
            + "last_error, created_at, updated_at FROM memory_es_delete_outbox "
            + "WHERE status = 'PENDING' AND (next_retry_at IS NULL OR next_retry_at <= NOW()) "
            + "ORDER BY id ASC LIMIT #{limit}")
    List<MemoryEsDeleteOutbox> selectDue(int limit);

    /**
     * 推进任务状态：带 status 前置条件防重复消费。
     *
     * <p><b>绕过租户拦截器</b>：与 selectDue 同性质——后台 job 线程无请求身份，
     * 若不忽略则 UPDATE 被加 tenant_id IS NULL 条件导致 affected=0（实测缺陷）。
     * 任务归属由队列行的 tenant_id/user_id 字段承载，删除时按 memory_id 幂等。
     * @param id 业务主键
     * @param status 目标状态
     * @param attempts 已尝试次数
     * @param nextRetryAt 下次重试时间
     * @param lastError 脱敏错误摘要
     * @return 实际影响的行数，零表示未命中条件
     */
    @InterceptorIgnore(tenantLine = "true")
    @Update("UPDATE memory_es_delete_outbox SET status = #{status}, attempts = #{attempts}, "
            + "next_retry_at = #{nextRetryAt}, last_error = #{lastError}, updated_at = NOW() "
            + "WHERE id = #{id} AND status = 'PENDING'")
    int advance(@Param("id") long id, @Param("status") String status,
                @Param("attempts") int attempts, @Param("nextRetryAt") LocalDateTime nextRetryAt,
                @Param("lastError") String lastError);
}
