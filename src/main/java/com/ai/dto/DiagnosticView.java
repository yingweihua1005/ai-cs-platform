package com.ai.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 查询层只返回授权摘要和已投影的树，原始 JSON 永不直接序列化。
 * @author ai-cs-platform
 */
@Getter
@Setter
public class DiagnosticView {
    /** 仅服务端用原始归属主体定位后台快照，禁止直接发送历史渠道标识。 */
    @JsonIgnore
    private String ownerId;
    /** 管理列表展示受控的平台编号，历史外部标识不回显。 */
    private String ownerLabel;
    private String turnId;
    private String sessionId;
    private int rounds;
    /** 本轮前面有多少较新的可见轮次，供历史直达时定位到正确页。 */
    private Integer newerRounds;
    private String status;
    private LocalDateTime createdAt;
    private String question;
    private String answer;
    private Long totalMs;
    private Long firstWriteMs;
    private Integer tokens;
    private Integer calls;
    private String availability;
    private String delivery;
    /** 只读详情查询当下的会话状态，不代表本轮已执行异步任务。 */
    private Boolean distillationEnabled;
    private Boolean memoryEnabled;
    private Boolean modelDebug;
    private String sessionState;
    private String distillationState;
    private Boolean distillationIncluded;
    private LocalDateTime closedAt;
    private Long summaryId;
    private Integer retryCount;
    private JsonNode distillation;
    private Integer writtenMemories;
    private Integer version;
    @JsonIgnore
    private String stored;
    private JsonNode detail;
}
