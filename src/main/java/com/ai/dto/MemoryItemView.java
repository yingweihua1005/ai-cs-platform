package com.ai.dto;

import java.time.LocalDateTime;
import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 长期记忆查看面板的单条视图（M2-f）：事实源字段 + 本轮召回命中标记。
 *
 * @author ai-cs-platform
 */
@Data
@AllArgsConstructor
public class MemoryItemView {
    private Long id;
    private String content;
    private String source;
    private String status;
    private LocalDateTime expiresAt;
    private LocalDateTime createdAt;
    private String embeddingStatus;
    private String embeddingModel;
    /** 是否在最近一轮被召回注入（仅传了 sessionId 时计算）。 */
    private boolean recalled;
}
