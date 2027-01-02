package com.ai.service.impl;

import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.config.RuntimeVersionSettings;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 只读工作台既有批次接口。仅直连本机，禁止跳转、代理、请求方传入目标或复用内部用户的登录态。
 * 无数据库事务、无结果缓存，响应和口令不得写日志。
 * @author ai-cs-platform
 */
@Component
@RequiredArgsConstructor
@Slf4j
final class EvaluationReportClient {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final RuntimeVersionSettings settings;

    /**
     * @param run 由本地已授权绑定确定的批次
     * @return 短生命周期原始详情，超时、超预算和非成功响应拒绝返回
     */
    JsonNode read(UUID run) {
        if (settings.getReportPort() == null) {
            throw new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        URI target = URI.create("http://127.0.0.1:" + settings.getReportPort() + "/aqp/v1/runs/" + run);
        try {
            var connection = (HttpURLConnection) target.toURL().openConnection(Proxy.NO_PROXY);
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setUseCaches(false);
                connection.setConnectTimeout(settings.getReportTimeoutMs());
                connection.setReadTimeout(settings.getReportTimeoutMs());
                String pair = settings.getReportUser() + ":" + settings.getReportPassword();
                connection.setRequestProperty("Authorization", "Basic " + Base64.getEncoder()
                        .encodeToString(pair.getBytes(StandardCharsets.US_ASCII)));
                int status = connection.getResponseCode();
                // 限制工作台传输预算，绝不把截断的报告当成小批次。
                int budget = settings.getReportMaxBytes();
                if (status != HttpURLConnection.HTTP_OK || connection.getContentLengthLong() > budget) {
                    log.warn("工作台批次读取被拒绝 status={}", status);
                    throw new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE);
                }
                try (var stream = connection.getInputStream()) {
                    byte[] raw = stream.readNBytes(budget + 1);
                    if (raw.length > budget) {
                        throw new IOException("工作台响应过大");
                    }
                    return JSON.readTree(raw);
                }
            } finally {
                connection.disconnect();
            }
        } catch (IOException unavailable) {
            log.warn("工作台读取失败 type={}", unavailable.getClass().getSimpleName());
            throw new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }
}
