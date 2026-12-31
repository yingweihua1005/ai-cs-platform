package com.ai.mapper;

import com.ai.entity.EvalTrial;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 试次存储与专用授权读取。
 * @author ai-cs-platform
 */
@Mapper
public interface EvalTrialMapper extends BaseMapper<EvalTrial> {
    /**
     * 同时核对账号、目标和现行授权。
     * @param config 服务端授权绑定
     * @return 有效授权数
     */
    @Select("""
            SELECT COUNT(*) FROM eval_grant g JOIN account a ON a.tenant_id=g.tenant_id
              AND CAST(a.id AS CHAR)=g.user_id
            WHERE g.tenant_id=#{tenantId} AND a.id=#{accountId} AND a.status='EVAL_ONLY'
              AND g.target_key=#{targetKey} AND g.project_key=#{projectKey} AND g.principal_ref=#{principalRef}
              AND g.grant_version=#{grantVersion} AND g.enabled=1 AND g.expires_at>UTC_TIMESTAMP(3)
            """)
    int active(com.ai.config.AiCsProperties.Evaluation config);

    /**
     * 保留幂等墓碑，批量清除过期签名材料。
     * @param tenant 专用租户
     * @return 销毁原件数量
     */
    @Update("""
            UPDATE eval_trial SET receipt_raw=NULL,terminal_facts=NULL,proof=NULL,key_id=NULL,next_seal_at=NULL
            WHERE tenant_id=#{tenant} AND expires_at<=UTC_TIMESTAMP(3)
            AND (receipt_raw IS NOT NULL OR terminal_facts IS NOT NULL OR next_seal_at IS NOT NULL)
            ORDER BY expires_at,id LIMIT 100
            """)
    int purge(long tenant);

    /**
     * 由业务 CAS 胜出者在同一事务登记，保留原始绑定和签名代次。
     * @param tenant 专用租户
     * @param turn 已终结的轮次
     * @param status 新终态
     * @return 更新行数
     */
    @Update("""
            UPDATE eval_trial SET terminal_at=UTC_TIMESTAMP(3),terminal_status=#{status},next_seal_at=UTC_TIMESTAMP(3)
            WHERE turn_id=#{turn} AND tenant_id=#{tenant} AND terminal_at IS NULL AND proof IS NULL
            """)
    int terminal(@org.apache.ibatis.annotations.Param("tenant") long tenant,
                 @org.apache.ibatis.annotations.Param("turn") long turn,
                 @org.apache.ibatis.annotations.Param("status") String status);
}
