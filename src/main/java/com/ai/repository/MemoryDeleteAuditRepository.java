package com.ai.repository;

import com.ai.entity.MemoryDeleteAudit;
import com.ai.mapper.MemoryDeleteAuditMapper;
import org.springframework.stereotype.Repository;

/**
 * 记忆删除审计的 repository（append-only）：只通过基类 save 写入，不暴露更新/删除。
 *
 * @author ai-cs-platform
 */
@Repository
public class MemoryDeleteAuditRepository extends BaseRepository<MemoryDeleteAudit> {

    /** 构造器：构造器注入 mapper（禁止字段注入）。 */
    public MemoryDeleteAuditRepository(MemoryDeleteAuditMapper mapper) {
        super(mapper);
    }
}
