package com.ai.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/**
 * 应用内诊断资源与开关。启动时校验，所有副本使用同一套配置。
 * @author ai-cs-platform
 */
@Getter
@Setter
@Component
@Validated
@ConfigurationProperties("aics.diagnostics")
public class DiagnosticSettings {
    /** 运维抓取专用，配置后普通会话凭证不得访问指标。 */
    @lombok.ToString.Exclude
    private String scrapeToken;
    private static final String ACCOUNT_PATTERN = "[0-9]+:[0-9]+";
    private static final int KEY_BYTES = 32;
    private String modelAccount;
    @lombok.ToString.Exclude
    private String modelKey;
    @org.springframework.beans.factory.annotation.Value("${server.address:}")
    private String bindAddress;

    /** 明文调试仅接受明确的单一主体，开关关闭时不分配采集器。 */
    public boolean modelAllowed(Long tenant, String user) {
        return enabled && capture && readable && modelKey != null && (tenant + ":" + user).equals(modelAccount);
    }

    /** 配置值不回显，禁止把误配的短口令作为抓取凭证。 */
    @jakarta.annotation.PostConstruct
    void validateScrapeToken() {
        if (modelAccount != null || modelKey != null) {
            boolean local = "127.0.0.1".equals(bindAddress) || "::1".equals(bindAddress);
            if (!local || modelAccount == null || !modelAccount.matches(ACCOUNT_PATTERN)
                    || modelKey == null || java.util.Base64.getDecoder().decode(modelKey).length != KEY_BYTES) {
                throw new IllegalStateException("本机模型调试需要回环地址、单一账号和 32 字节密钥");
            }
        }
        if (scrapeToken != null && !scrapeToken.matches(SCRAPE_PATTERN)) {
            throw new IllegalStateException("诊断抓取凭证格式不合规");
        }
    }

    private static final String SCRAPE_PATTERN = "[A-Za-z0-9_-]{32,128}";
    private boolean enabled;
    private boolean capture = true;
    /** 兼容旧配置，仅用于本机临时模型原文调试，普通管理视图不依赖此开关。 */
    private boolean readable;
    @Min(1) @Max(365)
    private int retentionDays = 14;
    @Min(1) @Max(200)
    private int waitMs = 200;
    @Min(1) @Max(4)
    private int writers = 4;
    @Min(1) @Max(32)
    private int queue = 32;
    @Min(1) @Max(16)
    private int readers = 16;
    @Min(8) @Max(160)
    private int nodes = 160;
    @Min(1024) @Max(49152)
    private int bytes = 49152;
    @Min(1) @Max(1000)
    private int batch = 200;
}
