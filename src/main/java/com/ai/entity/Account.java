package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 内部账号。口令只存 BCrypt 哈希，禁止明文；uk(tenant_id, username)。
 *
 * <p>字段与数据库表 {@code account} 一一对应（design.md §4.1）。使用 {@code @Data}
 * 消除 getter/setter 样板；主键 {@code IdType.AUTO} 表示由数据库自增生成，
 * 全局唯一，不依赖进程内计数器（多实例前提）。
 *
 * <p>时间字段统一用 {@code LocalDateTime}，与 JDBC 的 DATETIME 对齐，避免时区歧义。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("account")
public class Account {
    /** 账号 ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属租户 ID。 */
    private Long tenantId;

    /** 登录账号。 */
    @lombok.ToString.Exclude
    private String username;

    /** BCrypt 口令哈希。 */
    @lombok.ToString.Exclude
    private String passwordHash;

    /** 状态：ACTIVE / DISABLED。 */
    private String status;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 更新时间。 */
    private LocalDateTime updatedAt;
}
