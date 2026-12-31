package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

/**
 * 轮次交付进度行。主键取自业务轮次，所有推进使用仓储条件更新。
 * @author ai-cs-platform
 */
@Getter
@Setter
@TableName("turn_completion")
public class TurnCompletionRecord {
    @TableId(type = IdType.INPUT)
    private Long turnId;
    private Long tenantId;
    private String executionId;
    private String deliveryMode;
    private String deliveryState;
    private String snapshotState;
    private Long terminalSeq;
    private Long claimVersion;
}
