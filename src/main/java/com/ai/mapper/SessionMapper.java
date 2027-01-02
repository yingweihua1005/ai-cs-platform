package com.ai.mapper;

import com.ai.dto.SessionHistory;
import com.ai.entity.Session;
import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * Session 的 MyBatis mapper：只承载单表 CRUD 与 SQL 映射，不含业务语义。
 *
 * <p>业务条件组合（Wrapper 构造、幂等查询等）收在 repository 层，
 * service 只依赖 repository，不直接依赖 mapper（CONSTITUTION §7.1，ArchUnit 门禁校验）。
 *
 * @author ai-cs-platform
 */
@Mapper
public interface SessionMapper extends BaseMapper<Session> {

    /**
     * 先在本人轮次内聚合，再按首轮主键取标题。租户条件由统一拦截器注入各表，
     * 只读有轮次的会话，避免提交被拒后残留的空行占据侧栏。
     * @param user 登录用户
     * @return 最近提问时间相同则按最新轮次编号倒序
     */
    @Options(timeout = 3)
    @Select("""
            SELECT CAST(s.id AS CHAR) AS sessionId, s.status, f.user_message AS title, r.lastActive
            FROM session s JOIN (
                SELECT t.session_id, MIN(t.id) AS firstId, MAX(t.id) AS lastId, MAX(t.created_at) AS lastActive
                FROM turn t WHERE t.user_id=#{user} GROUP BY t.session_id
            ) r ON r.session_id=s.id
            JOIN turn f ON f.id=r.firstId AND f.user_id=s.user_id
            WHERE s.user_id=#{user} ORDER BY r.lastActive DESC, r.lastId DESC
            """)
    List<SessionHistory.Summary> recent(@Param("user") String user);

    /**
     * 仅成功或失败终态可带最终答复，取消时的审计片段不进入 DTO。
     * @param user 登录用户
     * @param sessionId 已校验归属的会话
     * @param before 早于该轮次，首次为空
     * @return 最新一轮在前的问答
     */
    @Options(timeout = 3)
    @Select("""
            <script>
            SELECT CAST(id AS CHAR) AS turnId, status, user_message AS question,
                   CASE WHEN status IN ('SUCCEEDED','FAILED') THEN answer END AS answer,
                   total_tokens AS totalTokens, model_calls AS modelCalls,
                   feedback_rating AS feedbackRating, feedback_resolved AS feedbackResolved, feedback_version AS feedbackVersion
            FROM turn WHERE user_id=#{user} AND session_id=#{sessionId}
            <if test="before != null">AND id &lt; #{before}</if>
            ORDER BY id DESC
            </script>
            """)
    List<SessionHistory.Message> messages(@Param("user") String user, @Param("sessionId") long sessionId,
                                           @Param("before") Long before);

    /** 在排序与限量前排除评测租户，关闭评测或授权过期也不能将历史试次拿去蒸馏。 */
    String SCOPE = "s.tenant_id NOT IN (SELECT tenant_id FROM eval_grant) AND s.id >= #{minId} "
            + "AND (#{account}='' OR CONCAT(s.tenant_id,':',s.user_id)=#{account}) AND ";

    /**
     * 扫描空闲超时且仍 ACTIVE 的会话（M3 触发，平台级后台任务专用）。
     *
     * <p><b>刻意绕过租户拦截器</b>：空闲扫描是平台级维护动作，必须跨所有租户；
     * 调度线程没有请求身份，带租户条件会一条也扫不到。这是平台级扫描方法之一。
     *
     * <p><b>空闲基准（D-M3-10）</b>：用该会话最新一轮 turn 的 created_at；
     * 无 turn 的空会话回退 session.created_at。<b>不用 session.updated_at</b>——
     * 实测它只在建会话时写入，不随每轮更新。
     *
     * @param cutoff 空闲判定的时间下限（早于此时刻最后活跃的会话入选）
     * @param minId 灰度起始会话号
     * @param account 可选目标主体
     * @param limit  返回条数上限（扫描批大小，平台级任务有界）
     * @return 空闲且 ACTIVE 的会话列表（按 id 升序）
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT s.* FROM session s "
            + "LEFT JOIN (SELECT session_id, MAX(created_at) AS last_active FROM turn GROUP BY session_id) t "
            + "ON t.session_id = s.id "
            + "WHERE " + SCOPE + "s.status = 'ACTIVE' AND COALESCE(t.last_active, s.created_at) < #{cutoff} "
            + "ORDER BY s.id ASC LIMIT #{limit}")
    List<Session> selectIdleActiveSessions(@Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit,
            @Param("minId") long minId, @Param("account") String account);

    /**
     * 扫描待蒸馏的已关闭会话（M3，平台级后台任务专用）。
     *
     * <p>候选：CLOSED 且无摘要 / 摘要 PENDING（崩溃续跑）/ 摘要 FAILED 且已过退避时间。
     * 退避间隔按 retry_count 分档（1s/5s/15s），用 TIMESTAMPDIFF 在 SQL 层判定，
     * 避免把还在退避窗口内的失败会话反复捞起空转。
     *
     * <p><b>FAILED 非永久终态</b>：retry_count 未超限走短退避；已达上限则走长冷却
     * （failedRecheckIntervalMs，默认 1h），让依赖恢复后能在下个窗口续跑
     * （design-m3 §7"恢复端点后下个窗口可续"）。两种 FAILED 条件合并进扫描，
     * 超时限者命中长冷却分支而非被永久排除。
     *
     * @param maxRetries 短退避的最大重试次数（超过走长冷却）
     * @param now        扫描时刻（退避窗口判定的当前时间）
     * @param delay1Ms   第 1 次失败后的退避间隔（毫秒）
     * @param delay2Ms   第 2 次失败后的退避间隔（毫秒）
     * @param delay3Ms   第 3 次及以后失败的退避间隔（毫秒）
     * @param recheckMs  重试超限后的长冷却间隔（毫秒，默认 1h）
     * @param minId 灰度起始会话号
     * @param account 可选目标主体
     * @param limit      返回条数上限（扫描批大小，平台级任务有界）
     * @return 待蒸馏会话列表（按 id 升序）
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT s.* FROM session s "
            + "LEFT JOIN session_summary ss ON ss.session_id = s.id "
            + "WHERE " + SCOPE + "s.status = 'CLOSED' AND ("
            + "  ss.id IS NULL OR ss.status = 'DISTILL_PENDING' OR "
            // MySQL TIMESTAMPDIFF 无 MILLISECOND 单位（实测 SQL 语法错），改用 MICROSECOND × 1000
            + "  (ss.status = 'DISTILL_FAILED' AND ("
            + "     (ss.retry_count < #{maxRetries} AND "
            + "      TIMESTAMPDIFF(MICROSECOND, ss.updated_at, #{now}) >= "
            + "        (CASE ss.retry_count WHEN 1 THEN #{d1} WHEN 2 THEN #{d2} ELSE #{d3} END) * 1000) "
            + "     OR (ss.retry_count >= #{maxRetries} AND "
            + "      TIMESTAMPDIFF(MICROSECOND, ss.updated_at, #{now}) >= #{recheckMs} * 1000)"
            + "  ))"
            + ") ORDER BY s.id ASC LIMIT #{limit}")
    List<Session> selectDistillCandidates(@Param("maxRetries") int maxRetries,
                                          @Param("now") LocalDateTime now,
                                          @Param("d1") long delay1Ms,
                                          @Param("d2") long delay2Ms,
                                          @Param("d3") long delay3Ms,
                                          @Param("recheckMs") long recheckMs,
                                          @Param("limit") int limit,
            @Param("minId") long minId, @Param("account") String account);

    /** 按变更顺序读取本人反馈，时间相同按轮次编号排序。
     * @param user 本人账号
     * @param since 起始毫秒，含边界
     * @return 本页最新反馈
     */
    @Options(timeout = 3)
    @Select("""
            SELECT CAST(id AS CHAR) AS turnId, CAST(session_id AS CHAR) AS sessionId,
                   feedback_rating AS rating, feedback_resolved AS resolved, feedback_first_ms AS firstMs,
                   feedback_ms AS changedMs, feedback_version AS revision
            FROM turn WHERE user_id=#{user} AND feedback_ms>=#{since}
            ORDER BY feedback_ms,id
            """)
    List<SessionHistory.Feedback> feedback(@Param("user") String user, @Param("since") long since);

}
