package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 平台用户主账号：统一身份体系的唯一号源（V6__platform_user.sql）。
 *
 * <p><b>与渠道凭证的区别</b>：本表的 {@code id} 是平台唯一主账号（数字，终身不变、跨端统一），
 * 与订单库 {@code order.customer_user_id} 共用同一数字空间；而 {@code channel_identity}
 * 里的 external_user_id 只是各渠道凭证（企微 userid / App unionid / Web 手机号），
 * 凭证可换、主账号不变——与京东 unionId、微信 openid↔unionid 同构。
 *
 * <p><b>为什么用数据库自增而非进程内计数器</b>：多实例（K8s 多 Pod）并发首次接入时，
 * 必须由 MySQL AUTO_INCREMENT 统一分配，进程内 AtomicLong 会撞号（用户长期约定）。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("platform_user")
public class PlatformUser {
    /** 平台主账号 ID（数据库自增，全局唯一）。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 租户 ID（由 MyBatis-Plus 租户拦截器从 TenantContext 自动注入）。 */
    private Long tenantId;

    /** 状态：ACTIVE / DISABLED。 */
    private String status;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 更新时间。 */
    private LocalDateTime updatedAt;
}
