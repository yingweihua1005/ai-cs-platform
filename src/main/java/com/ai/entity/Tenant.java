package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 租户主数据。白名单表：自身没有 tenant_id 列，租户拦截器不对其加条件。
 *
 * <p>字段与数据库表 {@code tenant} 一一对应（design.md §4.1）。使用 {@code @Data}
 * 消除 getter/setter 样板；主键 {@code IdType.AUTO} 表示由数据库自增生成，
 * 全局唯一，不依赖进程内计数器（多实例前提）。
 *
 * <p>时间字段统一用 {@code LocalDateTime}，与 JDBC 的 DATETIME 对齐，避免时区歧义。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("tenant")
public class Tenant {
    /** 租户 ID（自增主键）。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 租户名称。 */
    private String name;

    /** 状态：ACTIVE / DISABLED。 */
    private String status;

    /**
     * 单用户每日 token 额度（tasks 3.4，V8 migration）。
     *
     * <p>NULL 表示用 {@code ai.cs.model.token.daily-user-quota} 全局默认值——
     * 多数租户无需单独配置；只有签了不同额度合同的租户才在表里覆盖。
     * 准入层每次读该列（短 TTL 缓存由 service 层控制），改列即时生效、无需重启。
     */
    private Integer dailyTokenQuota;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 更新时间。 */
    private LocalDateTime updatedAt;
}
