package com.ai.repository;

import com.ai.entity.MemoryEsDeleteOutbox;
import com.ai.mapper.MemoryEsDeleteOutboxMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.stereotype.Repository;

/**
 * ES 删除重试队列的 repository：承载业务化数据访问，service 不直接碰 mapper（CONSTITUTION §7.1）。
 *
 * @author ai-cs-platform
 */
@Repository
public class MemoryEsDeleteOutboxRepository extends BaseRepository<MemoryEsDeleteOutbox> {

    /** 构造器注入 mapper。 */
    public MemoryEsDeleteOutboxRepository(MemoryEsDeleteOutboxMapper mapper) {
        super(mapper);
    }

    /** 扫描到期任务（后台 job，mapper 已标注忽略租户拦截器）。 */
    public List<MemoryEsDeleteOutbox> listDue(int limit) {
        return getBaseMapper() instanceof MemoryEsDeleteOutboxMapper m ? m.selectDue(limit) : List.of();
    }

    /** 推进任务状态（成功=DONE / 失败=PENDING+退避），返回是否消费成功。 */
    public boolean advance(long id, String status, int attempts,
                           LocalDateTime nextRetryAt, String lastError) {
        return getBaseMapper() instanceof MemoryEsDeleteOutboxMapper m
                && m.advance(id, status, attempts, nextRetryAt, lastError) > 0;
    }
}
