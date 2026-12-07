package com.ai.channel.wecom;

import com.ai.config.AiCsProperties;
import org.springframework.stereotype.Component;

/**
 * 企微渠道配置供给器：把 AiCsProperties 里的 wecom 段转译为渠道层所需的窄接口。
 *
 * <p><b>为什么多包一层</b>：渠道层（com.ai.channel）依赖整个 AiCsProperties 会把
 * 模型端点、守卫、容量等无关配置暴露给渠道代码，耦合面过大。本类只透出渠道
 * 真正需要的字段（租户、BotID），渠道层面向接口编程，测试时用子类覆写直接构造。
 *
 * <p><b>租户 ID 语义</b>（tasks 7.4 决策）：R1 单 Bot 单租户，租户由配置
 * {@code ai.cs.wecom.tenant-id} 显式声明。StartupConfigValidator 在渠道启用时
 * fail-fast 校验（缺失拒绝启动），本类不兜底默认值——错误租户写出的数据是真实事故。
 *
 * <p><b>可继承设计</b>：类不声明 final、方法非 final，允许测试用匿名子类覆写
 * 取值方法构造替身（窄接口 + 薄替身），免去拉起整个 AiCsProperties 装配。
 *
 * @author ai-cs-platform
 */
@Component
public class WecomPropertiesSupplier {

    /** 类型化配置（含 wecom 段）。构造器注入（CONSTITUTION §7.1 禁止字段注入）。 */
    private final AiCsProperties properties;

    /**
     * 构造器：注入类型化配置。
     *
     * @param properties 应用配置（读 wecom 段）
     */
    public WecomPropertiesSupplier(AiCsProperties properties) {
        this.properties = properties;
    }

    /**
     * 本 Bot 绑定的租户 ID。
     *
     * @return 配置声明的租户 ID（渠道启用时必非 null——启动校验保证）
     */
    public Long tenantId() {
        return properties.getWecom().getTenantId();
    }

    /**
     * 本机器人 BotID（与长连接订阅用的 BotID 同源）。
     *
     * @return BotID
     */
    public String botId() {
        return properties.getWecom().getBotId();
    }
}
