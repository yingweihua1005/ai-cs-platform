package com.ai.repository;

import com.ai.entity.LongTermMemory;
import com.ai.mapper.LongTermMemoryMapper;
import java.util.List;
import org.springframework.stereotype.Repository;

/**
 * LongTermMemory 的 repository：介于 service 与 mapper 之间，承载该表的业务化数据访问。
 *
 * <p>继承 {@link BaseRepository} 复用单泛型 CRUD；租户条件由 MyBatis-Plus 拦截器
 * 在 SQL 层统一注入，本类不手写 tenant_id 条件（避免重复或漏加）。
 *
 * <p>构造器注入 mapper（禁止字段注入）：显式声明构造器并转发给父类。
 * 需要跨方法复用查询语义时在本类加方法，不让 service 直接拼 Wrapper。
 *
 * @author ai-cs-platform
 */
@Repository
public class LongTermMemoryRepository extends BaseRepository<LongTermMemory> {

    /**
     * 构造器：注入 LongTermMemory 对应的 mapper。
     *
     * @param mapper 该实体的 MyBatis-Plus mapper
     */
    public LongTermMemoryRepository(LongTermMemoryMapper mapper) {
        super(mapper);
    }

    /**
     * 补偿任务专用：跨租户扫描待向量化条目（mapper 层已标注忽略租户拦截器，理由见该处）。
     */
    public List<LongTermMemory> listPendingForCompensation(int limit) {
        return getBaseMapper() instanceof LongTermMemoryMapper ltmMapper
                ? ltmMapper.selectPendingForCompensation(limit)
                : List.of();
    }

    /**
     * CAS 推进 embedding 状态：返回 false 表示被并发删除或版本已变（不得回写旧实体）。
     *
     * @param id             记忆 ID
     * @param version        读到的版本号（CAS 前置条件）
     * @param embeddingStatus 目标状态 PENDING / DONE / FAILED
     * @param embeddingModel  模型名（DONE 时写）
     * @param attempts        本次累计失败次数（成功传 0）
     * @param nextRetryAt     下次补偿时间（成功传 null）
     */
    public boolean casUpdateEmbedding(long id, int version, String embeddingStatus,
                                      String embeddingModel, int attempts,
                                      java.time.LocalDateTime nextRetryAt) {
        return getBaseMapper() instanceof LongTermMemoryMapper ltmMapper
                && ltmMapper.casUpdateEmbedding(id, version, embeddingStatus,
                        embeddingModel, attempts, nextRetryAt) > 0;
    }

    /**
     * CAS 软删：并发下只有一个实例拿到 true；其余视为幂等，不重复墓碑/审计。
     */
    public boolean casSoftDelete(long id, int version, java.time.LocalDateTime now) {
        return getBaseMapper() instanceof LongTermMemoryMapper ltmMapper
                && ltmMapper.casSoftDelete(id, version, now) > 0;
    }

    /**
     * 人工重放 FAILED 条目：清退避、置 PENDING，供补偿任务下一轮捞起。
     */
    public int resetFailedForReplay(String userId) {
        return getBaseMapper() instanceof LongTermMemoryMapper ltmMapper
                ? ltmMapper.resetFailedForReplay(userId) : 0;
    }

    /**
     * 全量重建 ES：跨租户分页扫描 ACTIVE 记忆（mapper 已标注忽略租户拦截器，理由见该处）。
     */
    public List<LongTermMemory> listActivePage(int limit, int offset) {
        return getBaseMapper() instanceof LongTermMemoryMapper ltmMapper
                ? ltmMapper.selectActivePage(limit, offset) : List.of();
    }

    /**
     * CAS 停用一条记忆（V12 更正语义）：返回 false 表示已被并发更正/删除，调用方不得再当作成功。
     */
    public boolean casDeactivate(long id, int version) {
        return getBaseMapper() instanceof LongTermMemoryMapper ltmMapper
                && ltmMapper.casDeactivate(id, version) > 0;
    }
}
