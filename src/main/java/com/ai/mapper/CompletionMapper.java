package com.ai.mapper;

import com.ai.diagnostic.TurnTrace;
import com.ai.entity.Turn;
import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 应用内终态交付和诊断进度。在线读写均受租户拦截，跨租户仅用于不对外的到期领取。
 * @author ai-cs-platform
 */
@Mapper
public interface CompletionMapper extends com.baomidou.mybatisplus.core.mapper.BaseMapper<com.ai.entity.TurnCompletionRecord> {
    /**
     * 与业务 CAS 同事务，只接受该执行代次。
     * @param id 业务主键
     * @param generation 受理时的执行代次
     * @param state 目标进度状态
     * @return 实际影响的行数，零表示未命中条件
     */
    @Insert("""
            INSERT INTO turn_completion(turn_id,tenant_id,execution_id,delivery_mode,snapshot_state,retry_at,delivery_retry_at)
            SELECT id,tenant_id,execution_id,delivery_mode,#{state},
            IF(#{state}='PENDING',TIMESTAMPADD(SECOND,30,NOW()),NULL),TIMESTAMPADD(SECOND,30,NOW())
            FROM turn WHERE id=#{id} AND execution_id=#{generation}
            """)
    int register(long id, String generation, String state);

    /**
     * 只有当前领取者能确认写入，事务回滚会释放本次认领。
     * @param id 业务主键
     * @param version 期望版本，冲突时禁止覆盖
     * @param state 目标进度状态
     * @return 实际影响的行数，零表示未命中条件
     */
    @org.apache.ibatis.annotations.Options(timeout = 1)
    @Update("""
            UPDATE turn_completion SET snapshot_state=#{state},retry_at=NULL
            WHERE turn_id=#{id} AND snapshot_state='PENDING' AND claim_version=#{version}
            """)
    int snapshot(long id, long version, String state);

    /**
     * 从业务行取得真实身份和结果，禁止由调用端指定归属。
     * @param id 业务主键
     * @param value 脱敏快照
     * @param valid 是否有原始执行计时
     * @param days 时间窗口天数
     * @return 实际影响的行数，零表示未命中条件
     */
    @org.apache.ibatis.annotations.Options(timeout = 1)
    @Insert("""
            INSERT INTO turn_diagnostic(tenant_id,user_id,session_id,turn_id,status,total_ms,timing_valid,
            schema_version,user_message_masked,answer_masked,detail_json,expires_at)
            SELECT tenant_id,user_id,session_id,id,status,#{value.totalMs},#{valid},2,
            #{value.question},#{value.answer},#{value.json},TIMESTAMPADD(DAY,#{days},NOW())
            FROM turn WHERE id=#{id}
            """)
    int insertSnapshot(long id, TurnTrace.Snapshot value, boolean valid, int days);

    /**
     * 合并式仅记录当前连接写入结果，分离式记录通知状态。
     * @param id 业务主键
     * @param state 目标进度状态
     * @return 实际影响的行数，零表示未命中条件
     */
    @Update("""
            UPDATE turn_completion SET delivery_state=#{state},
            delivery_retry_at=IF(#{state}='RETRY',delivery_retry_at,NULL)
            WHERE turn_id=#{id} AND delivery_state IN ('PENDING','RETRY')
            """)
    int delivered(long id, String state);

    /**
     * 只锁当前租户的已提交进度，调用者必须在事务内一次性写入正文与终态。
     * @param id 业务轮次
     * @return 分离式交付进度，缺失时拒绝推送
     */
    @Select("SELECT * FROM turn_completion WHERE turn_id=#{id} AND delivery_mode='SPLIT' FOR UPDATE")
    com.ai.entity.TurnCompletionRecord lockDelivery(long id);

    /**
     * 分离式序号一经分配不再改变。
     * @param id 业务主键
     * @param seq 本次建议的终态序号
     * @return 实际影响的行数，零表示未命中条件
     */
    @Update("""
            UPDATE turn_completion SET terminal_seq=#{seq}
            WHERE turn_id=#{id} AND delivery_mode='SPLIT' AND terminal_seq IS NULL
            """)
    int reserve(long id, long seq);

    /**
     * 全局积压包含已耗尽自动重试的记录，防止长期无法交付时监控错误归零。
     * @param scope 正数限定评测租户，零排除全部评测租户（含授权过期）
     * @return 未交付或尚无快照的进度数及最老等待秒数
     */
    @InterceptorIgnore(tenantLine = "true")
    @org.apache.ibatis.annotations.Options(timeout = 1)
    @Select("""
            SELECT COUNT(*) AS pending,
                   COALESCE(GREATEST(0,TIMESTAMPDIFF(SECOND,MIN(created_at),NOW())),0) AS oldest,
                   COALESCE(SUM(snapshot_state='PENDING'),0) AS snapshots,
                   COALESCE(SUM(delivery_state IN ('PENDING','RETRY')),0) AS deliveries,
                   COALESCE(SUM((attempts>=6 AND retry_at IS NOT NULL)
                     OR (delivery_attempts>=6 AND delivery_retry_at IS NOT NULL)),0) AS exhausted
            FROM turn_completion WHERE ((#{scope}>0 AND tenant_id=#{scope})
                OR (#{scope}=0 AND tenant_id NOT IN (SELECT tenant_id FROM eval_grant)))
              AND (retry_at IS NOT NULL OR delivery_retry_at IS NOT NULL)
            """)
    java.util.Map<String, Number> backlog(long scope);

    /**
     * 一次扫描有界，仅领取已到期且未处于其他执行者租期的记录。
     * @param size 每批最大条数
     * @param scope 正数限定评测租户，零排除全部评测租户（含授权过期）
     * @return 到期且允许接管的轮次
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            SELECT t.id,t.tenant_id,t.user_id,t.session_id,t.delivery_mode,t.status,t.execution_id
            FROM turn_completion c JOIN turn t ON t.id=c.turn_id AND t.tenant_id=c.tenant_id
            WHERE ((#{scope}>0 AND t.tenant_id=#{scope})
                OR (#{scope}=0 AND t.tenant_id NOT IN (SELECT tenant_id FROM eval_grant)))
              AND (c.retry_at<=NOW()) AND c.attempts<6 ORDER BY c.retry_at,c.turn_id LIMIT #{size}
            """)
    List<Turn> due(int size, long scope);

    /**
     * 只扫描到期交付，诊断表持续不可写时交付仍有自己的重试机会。
     * @param size 单次上限
     * @param scope 正数限定评测租户，零排除全部评测租户（含授权过期）
     * @return 待通知的真实轮次
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            SELECT t.id,t.tenant_id,t.user_id,t.session_id,t.delivery_mode,t.status,t.execution_id
            FROM turn_completion c JOIN turn t ON t.id=c.turn_id AND t.tenant_id=c.tenant_id
            WHERE ((#{scope}>0 AND t.tenant_id=#{scope})
                OR (#{scope}=0 AND t.tenant_id NOT IN (SELECT tenant_id FROM eval_grant)))
              AND (c.delivery_retry_at<=NOW()) AND c.delivery_attempts<6
            ORDER BY c.delivery_retry_at,c.turn_id LIMIT #{size}
            """)
    List<Turn> dueDeliveries(int size, long scope);

    /**
     * 领取交付不推进快照栅栏。先用旧次数计算时间，避免依赖赋值顺序。
     * @param id 业务轮次
     * @return 唯一胜出者受影响行数为一
     */
    @Update("""
            UPDATE turn_completion SET
            delivery_retry_at=TIMESTAMPADD(SECOND,CASE delivery_attempts WHEN 0 THEN 30 WHEN 1 THEN 60
            WHEN 2 THEN 120 ELSE 300 END,NOW()),delivery_attempts=delivery_attempts+1
            WHERE turn_id=#{id} AND delivery_retry_at<=NOW() AND delivery_attempts<6
            AND delivery_state IN ('PENDING','RETRY')
            """)
    int claimDelivery(long id);

    /**
     * 以数据库时间推进重试窗口，旧写入者由版本栅栏拦截。
     * @param id 业务主键
     * @return 实际影响的行数，零表示未命中条件
     */
    @Update("""
            UPDATE turn_completion SET claim_version=claim_version+1,
            retry_at=TIMESTAMPADD(SECOND,CASE attempts WHEN 0 THEN 30 WHEN 1 THEN 60
            WHEN 2 THEN 120 ELSE 300 END,NOW()),attempts=attempts+1
            WHERE turn_id=#{id} AND snapshot_state='PENDING' AND retry_at<=NOW() AND attempts<6
            """)
    int claim(long id);

    /**
     * 精确加载当次代次。
     * @param id 业务主键
     * @return 当前领取版本
     */
    @Select("SELECT claim_version FROM turn_completion WHERE turn_id=#{id}")
    long version(long id);

    /**
     * 到期只清理快照和可检索文本，保留到期标识用于历史展示。
     * @param size 每批最大条数
     * @param scope 正数限定评测租户，零排除全部评测租户（含授权过期）
     * @return 实际影响的行数，零表示未命中条件
     */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            UPDATE turn_diagnostic SET detail_json=NULL,user_message_masked='',answer_masked=NULL
            WHERE ((#{scope}>0 AND tenant_id=#{scope})
                OR (#{scope}=0 AND tenant_id NOT IN (SELECT tenant_id FROM eval_grant)))
              AND (expires_at<=NOW()) AND detail_json IS NOT NULL ORDER BY expires_at,turn_id LIMIT #{size}
            """)
    int expire(int size, long scope);

    /**
     * 超期候选仍须竞争会话租约。只扫描新版受理的轮次。
     * @param seconds 会话失效窗口
     * @param size 批量上限
     * @param scope 正数限定评测租户，零排除全部评测租户（含授权过期）
     * @return 待检查轮次
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            SELECT id,tenant_id,user_id,session_id,status,execution_id,delivery_mode FROM turn
            WHERE ((#{scope}>0 AND tenant_id=#{scope})
                OR (#{scope}=0 AND tenant_id NOT IN (SELECT tenant_id FROM eval_grant)))
              AND (execution_id IS NOT NULL) AND status IN ('PENDING','RUNNING')
            AND updated_at<TIMESTAMPADD(SECOND,-#{seconds},NOW())
            ORDER BY updated_at,id LIMIT #{size}
            """)
    List<Turn> stale(long seconds, int size, long scope);

    /**
     * 持久化交付时钟，避免改写已封存的诊断。
     * @param id 业务轮次
     * @param elapsed 首段非空正文写出偏移
     * @return 首次成功写入的行数
     */
    @Update("UPDATE turn_completion SET first_write_ms=#{elapsed} WHERE turn_id=#{id} AND first_write_ms IS NULL")
    int firstWrite(long id, long elapsed);
}
