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

    /** 配置值不回显，禁止把误配的短口令作为抓取凭证。 */
    @jakarta.annotation.PostConstruct
    void validateScrapeToken() {
        if (scrapeToken != null && !scrapeToken.matches(SCRAPE_PATTERN)) {
            throw new IllegalStateException("诊断抓取凭证格式不合规");
        }
    }

    private static final String SCRAPE_PATTERN = "[A-Za-z0-9_-]{32,128}";
    private boolean enabled;
    private boolean capture = true;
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
