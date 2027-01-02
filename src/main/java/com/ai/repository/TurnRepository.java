package com.ai.repository;

import com.ai.entity.Turn;
import com.ai.mapper.TurnMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import org.springframework.stereotype.Repository;

/**
 * Turn 的 repository：介于 service 与 mapper 之间，承载该表的业务化数据访问。
 *
 * <p>继承 {@link BaseRepository} 复用单泛型 CRUD；租户条件由 MyBatis-Plus 拦截器
 * 在 SQL 层统一注入，本类不手写 tenant_id 条件（避免重复或漏加）。
 *
 * <p>构造器注入 mapper（禁止字段注入）：显式声明构造器并转发给父类。
 * 需要跨方法复用查询语义时在本类加方法，不让 service 直接拼 Wrapper。
 *
 * <p><b>状态迁移统一走本类的 CAS 方法</b>（见 {@link #transitionTo}）：
 * turn 是多写入方共享的状态机（执行线程、失败收口、取消收口、未来的僵尸轮次
 * 收割），「读-改-写」的 updateById 全字段覆盖会把并发方的变更静默覆盖
 * （丢失更新）。CAS 把迁移条件放进 WHERE，由 DB 原子保证「只有处于预期状态才迁移」。
 *
 * @author ai-cs-platform
 */
@Repository
public class TurnRepository extends BaseRepository<Turn> {

    /**
     * 构造器：注入 Turn 对应的 mapper。
     *
     * @param mapper 该实体的 MyBatis-Plus mapper
     */
    public TurnRepository(TurnMapper mapper) {
        super(mapper);
    }

    /**
     * 查询某会话最近 N 条 SUCCEEDED 轮次，按时间正序返回（供 AgentState 冷启动恢复重建上下文）。
     *
     * <p><b>为什么要正序</b>：模型上下文必须按「用户问→助手答」的时间顺序排列，倒序会让模型
     * 看到倒置的对话。实现上先按 created_at 倒序取最近 N 条（利用索引、LIMIT 有界），
     * 再在内存反转成正序——N 有界（默认 10），反转开销可忽略。
     *
     * <p><b>租户隔离</b>：不手写 tenant_id，由 MyBatis-Plus 租户拦截器在 SQL 层注入；
     * sessionId 全局唯一，租户条件只作为防御性冗余。排序字段 created_at 显式指定，
     * 满足「分页/限量查询必须带排序」的工程红线。
     *
     * @param sessionId 会话 ID
     * @param tenantId  租户 ID（拦截器会注入，此处显式用于语义清晰）
     * @param limit     最近条数上限（有界配置，防一次注入撑爆模型输入）
     * @return 按 created_at 正序的最近 N 条成功轮次；无数据返回空表
     */
    public List<Turn> findRecentSucceeded(long sessionId, long tenantId, int limit) {
        if (limit <= 0) {
            return Collections.emptyList();
        }
        LambdaQueryWrapper<Turn> query = new LambdaQueryWrapper<Turn>()
                .eq(Turn::getSessionId, sessionId)
                .eq(Turn::getTenantId, tenantId)
                .eq(Turn::getStatus, "SUCCEEDED")
                .isNotNull(Turn::getModelUserMessage)
                .orderByDesc(Turn::getCreatedAt, Turn::getId)
                .last("LIMIT " + limit);
        List<Turn> recent = getBaseMapper().selectList(query);
        Collections.reverse(recent);
        return recent;
    }

    /** @return 同主体的紧邻行；不能先筛选成功或非空，否则会越过取消和换题。 */
    public Turn previousRoute(long tenant, String user, long session, long before) {
        return ((TurnMapper) getBaseMapper()).previousRoute(tenant, user, session, before);
    }

    /** @return 在新租约和会话行锁保护下，是否已将超期前驱收口。 */
    public boolean expireRoute(long id, long ttlMs) {
        return ((TurnMapper) getBaseMapper()).expireRoute(id, Math.multiplyExact(ttlMs, 1000L)) == 1;
    }

    /** @return 仅从当前主体已成功的指定来源轮读取守卫放行的输入，禁止回查审计原文。 */
    public String approvedSource(long tenant, String user, long session, long origin) {
        Turn source = getBaseMapper().selectOne(new LambdaQueryWrapper<Turn>()
                .select(Turn::getModelUserMessage)
                .eq(Turn::getTenantId, tenant).eq(Turn::getUserId, user)
                .eq(Turn::getSessionId, session).eq(Turn::getId, origin).eq(Turn::getStatus, "SUCCEEDED"));
        return source == null ? null : source.getModelUserMessage();
    }

    /** 只为正在执行且已通过输入守卫的模型轮次记录可恢复的提问。 */
    public boolean recordModelUserMessage(long turnId, String modelUserMessage) {
        return getBaseMapper().update(null, new LambdaUpdateWrapper<Turn>()
                .eq(Turn::getId, turnId)
                .eq(Turn::getStatus, "RUNNING")
                .set(Turn::getModelUserMessage, modelUserMessage)) > 0;
    }

    /**
     * CAS 式状态迁移：仅当轮次当前状态等于 expectStatus 时，把 status 更新为
     * targetStatus，并刷新 updated_at（finished_at 由调用方按需附带）。
     *
     * <p>生成的 SQL 语义：
     * <pre>{@code
     * UPDATE turn SET status = ?, updated_at = ?, finished_at = ?
     * WHERE id = ? AND status = ?          -- 租户条件由拦截器自动追加
     * }</pre>
     *
     * <p><b>为什么用 CAS 而不是 getById + updateById</b>：updateById 是全字段覆盖写
     * （非空字段全部 SET），基于「读回来没被人改过」的隐式假设。多个写入方并发时
     * （执行收口 vs 失败收口 vs 未来的僵尸收割），后写者会用读到的旧快照覆盖先写者的
     * 终态。CAS 把状态前置条件放进 WHERE 子句，由 MySQL 行锁原子保证：状态已被
     * 别人迁移过则 affected rows = 0，调用方立刻知道并发冲突而不是静默覆盖。
     *
     * <p><b>本方法只迁 status 与时间列，不携带业务字段</b>：answer/token 四列等
     * 终态数据由专用方法（{@link #finishWithResult}）在同一事务语义下写入——
     * 这样 WHERE 前置条件始终是「单列状态判断」，可读且可审查。
     *
     * @param turnId      轮次 ID
     * @param expectStatus 预期当前状态（迁移前置条件，不满足则不更新）
     * @param targetStatus 目标状态
     * @return true=迁移成功；false=affected rows=0（状态已被并发方迁移或行不存在）
     */
    public boolean transitionTo(long turnId, String expectStatus, String targetStatus) {
        LambdaUpdateWrapper<Turn> wrapper = new LambdaUpdateWrapper<Turn>()
                .eq(Turn::getId, turnId)
                .eq(Turn::getStatus, expectStatus)
                .set(Turn::getStatus, targetStatus)
                .set(Turn::getUpdatedAt, LocalDateTime.now());
        return update(wrapper);
    }

    /**
     * CAS 式终态落库：携带完整终态数据（答复/失败原因/token 四列/recalledIds），
     * 仅当当前状态等于 expectStatus 时写入。
     *
     * <p>与 {@link #transitionTo} 的分工：transitionTo 只推状态机（PENDING→RUNNING 等
     * 中间迁移）；本方法写终态全部字段——正常成功、失败、取消、守卫拦截、寒暄短路、
     * 槽位门这些「一次写完收口」的场景。finishAt 在这里统一落。
     *
     * <p>answer/intent/routedAgent/slotOrderNo/recalledMemoryIds 可为 null：LambdaUpdateWrapper
     * 的 set 配合 null 值会显式写 NULL（这些列 DDL 允许 NULL）。errorReason 与 token 四列
     * 例外——DDL 是 NOT NULL DEFAULT（''/0），null 归一为列默认值写入，调用方成功场景
     * 直接传 null 即可，不必每个调用点都记得填空串/0。
     *
     * @param turnId        轮次 ID
     * @param expectStatus  预期当前状态（终态收口时通常是 RUNNING）
     * @param targetStatus  终态（SUCCEEDED/FAILED/INTERRUPTED）
     * @param answer        最终答复（守卫/复检后口径）
     * @param errorReason   失败原因（脱敏；成功传 null 或空）
     * @param intent        意图标签（未启用路由层时 null）
     * @param routedAgent   路由目标（未启用路由层时 null）
     * @param slotOrderNo   订单号槽位（无则 null）
     * @param inputTokens   输入 token（无计量场景传 null，归一 0）
     * @param outputTokens  输出 token（无计量场景传 null，归一 0）
     * @param totalTokens   合计 token（无计量场景传 null，归一 0）
     * @param modelCalls    模型调用次数（无计量场景传 null，归一 0）
     * @param recalledMemoryIds 召回记忆 ID 编码（无召回 null）
     * @return true=落库成功；false=状态已被并发方迁移（如已被失败收口标记）
     */
    public boolean finishWithResult(long turnId, String expectStatus, String targetStatus,
                                    String answer, String errorReason,
                                    String intent, String routedAgent, String slotOrderNo,
                                    Integer inputTokens, Integer outputTokens,
                                    Integer totalTokens, Integer modelCalls,
                                    String recalledMemoryIds) {
        return finishWithResult(turnId, expectStatus, targetStatus, answer, errorReason, intent,
                routedAgent, slotOrderNo, inputTokens, outputTokens, totalTokens, modelCalls, recalledMemoryIds, null);
    }

    /** @param routeSnapshot 审核后的紧邻接续状态，与终态在同一 CAS 中原子提交 @return 是否唯一提交者 */
    public boolean finishWithResult(long turnId, String expectStatus, String targetStatus,
                                    String answer, String errorReason, String intent, String routedAgent,
                                    String slotOrderNo, Integer inputTokens, Integer outputTokens,
                                    Integer totalTokens, Integer modelCalls, String recalledMemoryIds, String routeSnapshot) {
        LocalDateTime now = LocalDateTime.now();
        LambdaUpdateWrapper<Turn> wrapper = new LambdaUpdateWrapper<Turn>()
                .eq(Turn::getId, turnId)
                .eq(Turn::getStatus, expectStatus)
                .set(Turn::getStatus, targetStatus)
                .set(Turn::getAnswer, answer)
                .set(Turn::getRouteSnapshot, routeSnapshot)
                // DDL：error_reason NOT NULL DEFAULT ''——null 归一空串，成功场景免传
                .set(Turn::getErrorReason, errorReason == null ? "" : errorReason)
                .set(Turn::getIntent, intent)
                .set(Turn::getRoutedAgent, routedAgent)
                .set(Turn::getSlotOrderNo, slotOrderNo)
                // DDL：token 四列 NOT NULL DEFAULT 0——null 归一 0（守卫拦截/寒暄短路等零调用场景）
                .set(Turn::getInputTokens, inputTokens == null ? 0 : inputTokens)
                .set(Turn::getOutputTokens, outputTokens == null ? 0 : outputTokens)
                .set(Turn::getTotalTokens, totalTokens == null ? 0 : totalTokens)
                .set(Turn::getModelCalls, modelCalls == null ? 0 : modelCalls)
                .set(Turn::getRecalledMemoryIds, recalledMemoryIds)
                .set(Turn::getFinishedAt, now)
                .set(Turn::getUpdatedAt, now);
        return update(wrapper);
    }

    /** 仅终态竞争胜者在原事务写入本轮已核对的原文。
     * @param id 当前轮次
     * @param evidence 已进入模型的带编号知识
     * @throws IllegalStateException 终态未匹配
     */
    public void storeEvidence(long id, String evidence) {
        if (!update(new LambdaUpdateWrapper<Turn>().eq(Turn::getId, id)
                .eq(Turn::getStatus, "SUCCEEDED").set(Turn::getQualityEvidence, evidence))) {
            throw new IllegalStateException("轮次知识记录写入失败");
        }
    }


    /** 条件写入当前轮次的用户反馈。
     * @param id 原始轮次
     * @param user 当前用户
     * @param stars 满意度星级
     * @param solved 是否已解决
     * @param version 客户端看到的版本
     * @return 是否更新
     */
    public boolean feedback(long id, String user, int stars, boolean solved, long version) {
        return ((TurnMapper) getBaseMapper()).feedback(id, user, stars, solved, version) == 1;
    }

}
