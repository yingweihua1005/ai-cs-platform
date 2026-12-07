package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 渠道凭证到平台主账号的绑定（V7__channel_user_binding.sql）。
 *
 * <p><b>与 channel_identity 的分工</b>：本表只回答「这个渠道凭证是谁」——
 * uk(tenant_id, channel, external_user_id) 保证同一凭证在租户内只指向一个
 * 数字主账号（换群、换会话、换端都不变）；{@code channel_identity} 回答
 * 「这个人在当前会话上下文里用哪个 session」，唯一键含 external_chat_id，
 * 所以群聊彼此隔离。两张表合起来才完整表达「一人一号、多会话」。
 *
 * <p><b>为什么单独建表而不是塞进 channel_identity</b>：会话是按 chat 隔离的，
 * 一个人有多行 channel_identity；把「人」的属性挂在那张表上，每行各自分配
 * 主账号就会裂成多个账号（V6 的缺口）。绑定表的唯一键不含 chat，才是人的粒度。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("channel_user_binding")
public class ChannelUserBinding {

    /** 主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 租户 ID（由 MyBatis-Plus 租户拦截器从 TenantContext 自动注入）。 */
    private Long tenantId;

    /** 渠道标识：wecom / app / web。 */
    private String channel;

    /** 渠道凭证：企微 userid / App unionid / Web 登录标识（保持不变，不作业务主键）。 */
    private String externalUserId;

    /** 平台主账号 ID（platform_user.id，业务表与 MCP 验签统一使用）。 */
    private Long userId;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 更新时间。 */
    private LocalDateTime updatedAt;
}
