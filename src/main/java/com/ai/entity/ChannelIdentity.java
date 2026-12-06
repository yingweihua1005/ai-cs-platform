package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 渠道身份映射：外部 userid/chatid -> 内部 user_id/session_id。群聊与单聊隔离。
 *
 * <p>字段与数据库表 {@code channel_identity} 一一对应（design.md §4.1）。使用 {@code @Data}
 * 消除 getter/setter 样板；主键 {@code IdType.AUTO} 表示由数据库自增生成，
 * 全局唯一，不依赖进程内计数器（多实例前提）。
 *
 * <p>时间字段统一用 {@code LocalDateTime}，与 JDBC 的 DATETIME 对齐，避免时区歧义。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("channel_identity")
public class ChannelIdentity {
    /** 映射 ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 租户 ID。 */
    private Long tenantId;

    /** 渠道：wecom / app / web。 */
    private String channel;

    /** 渠道侧用户标识。 */
    private String externalUserId;

    /** 渠道侧会话标识（群 chatid）。 */
    private String externalChatId;

    /** 会话类型：group / single。 */
    private String chatType;

    /** 内部用户 ID。 */
    private String userId;

    /** 当前绑定会话 ID。 */
    private Long sessionId;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 更新时间。 */
    private LocalDateTime updatedAt;
}
