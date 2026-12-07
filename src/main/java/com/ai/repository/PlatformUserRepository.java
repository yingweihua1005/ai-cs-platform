package com.ai.repository;

import com.ai.entity.PlatformUser;
import com.ai.mapper.PlatformUserMapper;
import org.springframework.stereotype.Repository;

/**
 * PlatformUser 的 repository：封装主账号的分配与查询。
 *
 * <p>租户条件由 MyBatis-Plus 拦截器在 SQL 层统一注入（本类不手写 tenant_id，
 * 与 ChannelIdentityRepository 同一纪律）。分配主账号走数据库自增：插入一条
 * ACTIVE 行后由 MyBatis-Plus 回填自增 id，多实例并发不撞号。
 *
 * @author ai-cs-platform
 */
@Repository
public class PlatformUserRepository extends BaseRepository<PlatformUser> {

    /**
     * 构造器：注入 PlatformUser 对应的 mapper。
     *
     * @param mapper 该实体的 MyBatis-Plus mapper
     */
    public PlatformUserRepository(PlatformUserMapper mapper) {
        super(mapper);
    }

    /**
     * 分配一个新的平台主账号：插入 ACTIVE 行，由数据库自增产生全局唯一 id。
     *
     * <p>为什么插入即分配：主账号不需要业务属性（昵称/等级等后续 R2 再补），
     * 此刻唯一语义就是「占一个全局唯一数字 ID」。租户 ID 由拦截器自动注入，
     * 调用方必须在 TenantContext 已设置身份的链路里调用（渠道消费路径已保证）。
     *
     * <p>多实例安全：AUTO_INCREMENT 是数据库级别的全局序号；并发插入各拿各的 id，
     * 无需分布式锁（与用户长期约定「全局序号用 DB 自增」一致）。
     *
     * @return 新分配的主账号 ID（数据库回填）
     */
    public Long allocate() {
        PlatformUser user = new PlatformUser();
        user.setStatus("ACTIVE");
        save(user);
        return user.getId();
    }
}
