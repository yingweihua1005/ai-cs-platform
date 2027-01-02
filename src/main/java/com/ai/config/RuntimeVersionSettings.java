package com.ai.config;

import jakarta.validation.constraints.Pattern;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/**
 * 版本写入独立于诊断与评测开关。回退仅停采，不清历史。
 * @author ai-cs-platform
 */
@Getter
@Setter
@Validated
@Component
@ConfigurationProperties("aics.versions")
public class RuntimeVersionSettings {
    private boolean enabled;

    /** 受控源码与内部规则的额外权限，必须同时匹配认证租户和账号。 */
    private java.util.Set<@Pattern(regexp = "[0-9]+:[0-9]+") String> readers = java.util.Set.of();

    /** @return 配置为空时仅能查看原有版本元数据。 */
    public boolean authorized(com.ai.common.TenantContext.Identity caller) {
        return readers.contains(caller.getTenantId() + ":" + caller.getUserId());
    }

    /** 仅接受流水线声明的完整提交号，开发目录不猜测 HEAD。 */
    @Pattern(regexp = "[a-f0-9]{40}")
    private String revision;

    /** 跨通道只读汇总授权与正文授权独立，默认均不开放。 */
    private java.util.Set<@Pattern(regexp = "[0-9]+:[0-9]+") String> evaluationReaders = java.util.Set.of();

    /** @return 是否获准查看当前配置的专用评测目标。 */
    public boolean evaluationsAllowed(com.ai.common.TenantContext.Identity caller) {
        return evaluationReaders.contains(caller.getTenantId() + ":" + caller.getUserId());
    }

    /** 工作台只接受本机回环请求，未配置时可单独查询本地绑定。 */
    @jakarta.validation.constraints.Min(1)
    @jakarta.validation.constraints.Max(65535)
    private Integer reportPort;
    @Pattern(regexp = "[A-Za-z0-9_.-]{1,96}")
    private String reportUser;
    @lombok.ToString.Exclude
    private String reportPassword;

    /** @return 账号、口令与端口必须同时设置，避免半配置静默禁用。 */
    @jakarta.validation.constraints.AssertTrue(message = "工作台只读连接配置不完整")
    public boolean isReportConfigurationValid() {
        if (reportPort == null) {
            return reportUser == null && reportPassword == null;
        }
        return reportUser != null && reportPassword != null && reportPassword.matches("[ -~]+")
                && !reportPassword.isBlank();
    }

    /** 仅限制对工作台单次读取的资源消耗，不裁剪组件和版本内容。 */
    @jakarta.validation.constraints.Min(1)
    private int reportTimeoutMs = 5000;
    @jakarta.validation.constraints.Min(1)
    @jakarta.validation.constraints.Max(2147483646)
    private int reportMaxBytes = 16777216;
}
