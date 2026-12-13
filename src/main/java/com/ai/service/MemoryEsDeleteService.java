package com.ai.service;

import com.ai.entity.MemoryEsDeleteOutbox;
import com.ai.repository.MemoryEsDeleteOutboxRepository;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * ES 删除重试队列的服务门面（V12）。
 *
 * <p><b>为什么需要</b>：架构门禁禁止 com.ai.memory 包直接依赖 repository；
 * MemoryEsDeleteJob 位于 memory 包，经本 service 访问队列（与 MemoryCompensationJob 同模式）。
 *
 * @author ai-cs-platform
 */
@Service
@RequiredArgsConstructor
public class MemoryEsDeleteService {

    private final MemoryEsDeleteOutboxRepository outboxRepository;

    /** 扫描到期任务（后台 job，跨租户，mapper 已忽略租户拦截器）。 */
    public List<MemoryEsDeleteOutbox> listDue(int limit) {
        return outboxRepository.listDue(limit);
    }

    /** 推进任务状态：成功=DONE，失败=PENDING+退避。 */
    public boolean advance(long id, String status, int attempts,
                           LocalDateTime nextRetryAt, String lastError) {
        return outboxRepository.advance(id, status, attempts, nextRetryAt, lastError);
    }
}
