package com.ai.mapper;

import com.ai.entity.Turn;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * Turn 的 MyBatis mapper：只承载单表 CRUD 与 SQL 映射，不含业务语义。
 *
 * <p>业务条件组合（Wrapper 构造、幂等查询等）收在 repository 层，
 * service 只依赖 repository，不直接依赖 mapper（CONSTITUTION §7.1，ArchUnit 门禁校验）。
 *
 * @author ai-cs-platform
 */
@Mapper
public interface TurnMapper extends BaseMapper<Turn> {

    /**
     * 同主体的严格前驱。排序后只取一条，不能按成功状态过滤。
     * @param tenant 已校验租户
     * @param user 当前用户
     * @param session 当前会话
     * @param before 轮次 ID 上界，不包含此值
     * @return 紧邻前驱，首轮返回 null
     */
    @Select("""
            SELECT id, status, route_snapshot, execution_id FROM turn
            WHERE tenant_id = #{tenant} AND user_id = #{user} AND session_id = #{session} AND id < #{before}
            ORDER BY id DESC LIMIT 1
            """)
    Turn previousRoute(@Param("tenant") long tenant, @Param("user") String user,
                       @Param("session") long session, @Param("before") long before);

    /**
     * 持有新租约且已锁定会话行时，按数据库时钟回收超过一个租期的前驱。
     * @param id 经当前主体查询得到的紧邻轮次
     * @param ttlMicros 租期微秒数
     * @return 影响行数，零表示尚未超期或其他执行者已完成
     */
    @Update("""
            UPDATE turn SET status = 'FAILED', error_reason = 'ROUTE_LEASE_EXPIRED',
                finished_at = NOW(), updated_at = NOW(), route_snapshot = NULL
            WHERE id = #{id} AND status IN ('RUNNING', 'PENDING')
                AND updated_at < TIMESTAMPADD(MICROSECOND, -#{ttlMicros}, NOW(6))
            """)
    int expireRoute(@Param("id") long id, @Param("ttlMicros") long ttlMicros);

    /** 仅更新本人成功轮次的预期反馈版本，数据库时间保证首次时间稳定。
     * @param id 来源轮次
     * @param user 本人标识
     * @param stars 满意度星级
     * @param solved 是否解决
     * @param version 编辑前的反馈版本
     * @return 成功更新为一，版本冲突为零
     */
    @Update("""
            UPDATE turn SET feedback_rating=#{stars},feedback_resolved=#{solved},
              feedback_first_ms=COALESCE(feedback_first_ms,FLOOR(UNIX_TIMESTAMP(NOW(3))*1000)),
              feedback_ms=FLOOR(UNIX_TIMESTAMP(NOW(3))*1000),feedback_version=feedback_version+1
            WHERE id=#{id} AND user_id=#{user} AND status='SUCCEEDED' AND feedback_version=#{version}
            """)
    int feedback(@Param("id") long id, @Param("user") String user, @Param("stars") int stars,
                 @Param("solved") boolean solved, @Param("version") long version);

}
