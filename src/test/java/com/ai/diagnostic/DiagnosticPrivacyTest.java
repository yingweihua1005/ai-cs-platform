package com.ai.diagnostic;

import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import com.ai.common.SafeExceptionTrace;
import com.ai.common.SafeLogMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * AT-DQ-06 日志、历史详情和标识的防回归检查。真实存储与浏览器另做验收。
 * @author ai-cs-platform
 */
class DiagnosticPrivacyTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void AT_DQ_04_legacyUsesPathAndType() throws Exception {
        var legacy = json.readTree("""
                {"guard":{"action":"SANITIZE","review":{"verdict":"BENIGN","reason":"privateMarker"}},
                 "knowledge":[{"tool":"search_knowledge","attempts":2,"title":"privateMarker",
                 "query":"privateMarker","reason":{"name":"privateMarker"}}],
                 "usage":{"total":{"input":30,"cached":"45"},"calls":[{"model":"deepseek-flash","raw":"privateMarker"}]},
                 "tools":{"note":"privateMarker"},"nodes":[{"type":"MODEL","note":"privateMarker"}]}
                """);
        var result = LegacyDiagnostic.project(legacy);
        assertEquals("BENIGN", result.at("/guard/review/verdict").textValue());
        assertEquals(2, result.at("/knowledge/0/attempts").intValue());
        assertEquals(30, result.at("/usage/total/input").intValue());
        assertFalse(result.has("nodes"));
        assertFalse(result.has("tools"));
        assertTrue(result.at("/usage/total/cached").isMissingNode());
        assertFalse(result.toString().contains("privateMarker"));
    }

    @Test
    void AT_DQ_06_exceptionChainAndTransportDoNotLeakBody() {
        var log = new LoggingEvent();
        log.setLoggerName("io.agentscope.core.model.transport.JdkHttpTransport");
        log.setMessage("Status: 401 | Error: privateMarker");
        log.setThrowableProxy(new ThrowableProxy(new IllegalStateException("privateMarker",
                new IllegalArgumentException("privateMarker"))));
        assertEquals("模型传输状态 HTTP 401", new SafeLogMessage().convert(log));
        String stack = new SafeExceptionTrace().convert(log);
        assertTrue(stack.contains("IllegalStateException"));
        assertTrue(stack.contains("IllegalArgumentException"));
        assertFalse(stack.contains("privateMarker"));
    }

    /** 登录、模型、抓取与知识服务的凭据都不能被默认字符串化。 */
    @Test
    void AT_DQ_06_credentialsExcludedFromGeneratedStrings() {
        String marker = java.util.UUID.randomUUID().toString();
        var request = new com.ai.dto.LoginRequest();
        request.setPassword(marker);
        var account = new com.ai.entity.Account();
        account.setPasswordHash(marker);
        var endpoint = new com.ai.config.AiCsProperties.Endpoint();
        endpoint.setApiKey(marker);
        var embedding = new com.ai.config.AiCsProperties.Memory();
        embedding.setEmbeddingApiKey(marker);
        var client = new com.ai.config.AiCsProperties.Mcp.Client();
        client.setCallerSecret(marker);
        var mcp = new com.ai.config.AiCsProperties.Mcp();
        mcp.setCallerSecret(marker);
        var wecom = new com.ai.config.AiCsProperties.Wecom();
        wecom.setSecret(marker);
        var knowledge = new com.ai.config.AiCsProperties.Knowledge();
        knowledge.setClientKey(marker);
        knowledge.setClientSecret(marker);
        var settings = new com.ai.config.DiagnosticSettings();
        settings.setScrapeToken(marker);
        for (Object data : java.util.List.of(request, account, new com.ai.dto.LoginResponse(marker, 1L),
                endpoint, embedding, mcp, client, wecom, knowledge, settings)) {
            assertFalse(data.toString().contains(marker), data.getClass().getName());
        }
    }

    @Test
    void AT_DQ_06_sensitiveIdentifiersAndFragments() {
        for (String value : new String[]{"token=privateMarker", "<svg privateMarker",
                "Cookie: privateMarker", "{\"title\":\"privateMarker", "签名 privateMarker"}) {
            assertFalse(SafeSummary.of(value).contains("privateMarker"));
        }
        assertNull(SafeSummary.identifier("doc-12345678901234"));
        assertEquals("kb-aft-return-001", SafeSummary.identifier("kb-aft-return-001"));
        var event = new LoggingEvent();
        event.setLoggerName("com.ai.diagnostic");
        event.setMessage("token=privateMarker");
        assertFalse(new SafeLogMessage().convert(event).contains("privateMarker"));
    }
}
