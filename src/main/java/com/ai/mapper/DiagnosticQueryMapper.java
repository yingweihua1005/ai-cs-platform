package com.ai.mapper;

import com.ai.dto.DiagnosticView;
import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;

/**
 * 管理查询由服务端指定租户，归属用户来自实际轮次。先限定范围，再按会话去重。
 * 每个 LEFT JOIN 包含归属约束，避免对错误归属的历史诊断泄漏任何预览。
 * @author ai-cs-platform
 */
@Mapper
@InterceptorIgnore(tenantLine = "true")
public interface DiagnosticQueryMapper {
    String FIELDS = """
            t.user_id AS ownerId,CAST(t.id AS CHAR) AS turnId,CAST(t.session_id AS CHAR) AS sessionId,
            t.status,t.created_at AS createdAt,
            IF(d.schema_version=1 AND t.model_calls=0,NULL,t.total_tokens) AS tokens,
            IF(d.schema_version=1,NULLIF(t.model_calls,0),t.model_calls) AS calls,
            d.user_message_masked AS question,d.answer_masked AS answer,d.schema_version AS version,
            IF(d.timing_valid=1,d.total_ms,NULL) AS totalMs,c.delivery_state AS delivery,c.first_write_ms AS firstWriteMs,
            CASE WHEN t.status IN ('RUNNING','PENDING') THEN 'RUNNING'
                 WHEN d.expires_at<=NOW() THEN 'EXPIRED'
                 WHEN d.schema_version=1 THEN 'LEGACY'
                 WHEN c.snapshot_state='PENDING' AND c.attempts>=6 THEN 'WRITE_FAILED'
                 WHEN c.snapshot_state IN ('SAVED','RECOVERED') AND d.turn_id IS NULL THEN 'MISSING'
                 WHEN c.snapshot_state IS NOT NULL THEN c.snapshot_state ELSE 'MISSING' END AS availability
            """;
    String JOINS = """
             FROM turn t
             LEFT JOIN turn_diagnostic d ON d.turn_id=t.id AND d.tenant_id=t.tenant_id
               AND d.user_id=t.user_id AND d.session_id=t.session_id
             LEFT JOIN turn_completion c ON c.turn_id=t.id AND c.tenant_id=t.tenant_id
            """;
    /** 专用租户无论授权是否到期都不进入普通管理视图。 */
    String SUBJECT = " WHERE t.tenant_id=#{tenant} AND NOT EXISTS "
            + "(SELECT 1 FROM eval_grant g WHERE g.tenant_id=t.tenant_id) ";
    String OWNER = JOINS + SUBJECT;

    /**
     * 仅本机原文调试检查独立临时授权，常规诊断不查询该表。
     * @param tenant 认证租户
     * @param user 认证用户
     * @return 是否持有有效授权
     */
    @Select("""
            SELECT COUNT(*) FROM diagnostic_grant g JOIN account a
            ON g.tenant_id=a.tenant_id AND g.account_id=a.id
            WHERE g.tenant_id=#{tenant} AND CAST(a.id AS CHAR)=#{user}
            AND a.status='ACTIVE' AND g.enabled=1 AND g.expires_at>NOW()
            """)
    boolean debugGranted(long tenant, String user);

    /**
     * 列表只投影短字段，不读取 TEXT 节点。
     * @param tenant 认证租户
     * @param session 指定会话
     * @param turn 指定轮次
     * @param status 目标状态
     * @param q 脱敏摘要关键词
     * @param days 时间窗口天数
     * @return 按时间倒序的会话摘要
     */
    @Options(timeout = 1)
    @Select("""
            SELECT v.*, (SELECT COUNT(*) FROM turn s WHERE s.tenant_id=#{tenant} AND s.user_id=v.ownerId
            AND s.session_id=v.sessionId) AS rounds FROM (
            SELECT
            """ + FIELDS + """
            ,ROW_NUMBER() OVER(PARTITION BY t.session_id,t.user_id ORDER BY t.created_at DESC,t.id DESC) AS rn
            """ + OWNER + """
            AND (#{turn} IS NULL OR t.id=#{turn}) AND (#{session} IS NULL OR t.session_id=#{session})
            AND (#{status} IS NULL OR t.status=#{status})
            AND (#{turn} IS NOT NULL OR #{session} IS NOT NULL OR t.created_at>=TIMESTAMPADD(DAY,-#{days},NOW()))
            AND (#{q} IS NULL OR ((d.expires_at IS NULL OR d.expires_at>NOW())
              AND (INSTR(d.user_message_masked,#{q})>0 OR INSTR(d.answer_masked,#{q})>0)))
            ) v WHERE v.rn=1 ORDER BY v.createdAt DESC,CAST(v.sessionId AS UNSIGNED) DESC
            """)
    List<DiagnosticView> sessions(long tenant, Long session, Long turn, String status, String q, int days);

    /**
     * 历史轮次稳定分页。
     * @param tenant 认证租户
     * @param session 指定会话
     * @return 租户内指定会话内的轮次摘要
     */
    @Options(timeout = 1)
    @Select("SELECT " + FIELDS + OWNER + " AND t.session_id=#{session} ORDER BY t.created_at DESC,t.id DESC")
    List<DiagnosticView> turns(long tenant, long session);

    /**
     * 仅单轮详情允许读取诊断字段，过期原文由数据库端过滤。
     * @param tenant 认证租户
     * @param turn 指定轮次
     * @return 租户内轮次详情，越权或缺失统一不可见
     */
    @Options(timeout = 1)
    @Select("SELECT " + FIELDS + """
            ,s.status AS sessionState,s.closed_at AS closedAt,ss.status AS distillationState,
            ss.id AS summaryId,ss.retry_count AS retryCount,
            CASE WHEN ss.status='DISTILL_DONE' AND JSON_VALID(ss.summary_json)
              THEN JSON_LENGTH(ss.summary_json,'$.memories') END AS writtenMemories,
            IF(d.expires_at<=NOW(),NULL,d.detail_json) AS `stored`,
            (SELECT COUNT(*) FROM turn n WHERE n.tenant_id=#{tenant} AND n.user_id=t.user_id
              AND n.session_id=t.session_id AND
              (n.created_at>t.created_at OR (n.created_at=t.created_at AND n.id>t.id))) AS newerRounds
            """ + JOINS + """
             LEFT JOIN session s ON s.id=t.session_id AND s.tenant_id=t.tenant_id AND s.user_id=t.user_id
             LEFT JOIN session_summary ss ON ss.session_id=s.id AND ss.tenant_id=t.tenant_id AND ss.user_id=t.user_id
            """ + SUBJECT + " AND t.id=#{turn}")
    DiagnosticView detail(long tenant, long turn);
}
