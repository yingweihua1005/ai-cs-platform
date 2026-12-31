package com.ai.common;

import ch.qos.logback.classic.pattern.ClassicConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import java.util.regex.Pattern;

/**
 * 服务日志最后一道保护。SDK 出错时可能拼接响应正文和掩码后的密钥尾段，
 * 仅提取受控状态码。不可将日志原文复制进指标或诊断表。
 * @author ai-cs-platform
 */
public final class SafeLogMessage extends ClassicConverter {
    private static final String TRANSPORT = "io.agentscope.core.model.transport.";
    private static final Pattern HTTP = Pattern.compile("\\bStatus:\\s*([1-5][0-9]{2})\\b");
    private static final Pattern LONG_ID = Pattern.compile("(?<!\\d)\\d{11,}(?!\\d)");
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)bearer\\s+|kbsec-|\\bsk-[a-z0-9_-]{8,}|(?:authorization|api[-_]?key|secret|password"
                    + "|callerToken|signature|access_token|client[-_]?key|cookie|token|request[-_]?payload)[\"'\\s]*[:=]|"
                    + "(?:response\\s*body|request\\s*body|响应体原文)\\s*[:=]");

    /** 只输出单行摘要，禁止把下游异常文本当成受信字段。 */
    @Override
    public String convert(ILoggingEvent event) {
        String message = event.getFormattedMessage();
        if (message == null) {
            return "";
        }
        if (event.getLoggerName().startsWith(TRANSPORT)) {
            var status = HTTP.matcher(message);
            return status.find() ? "模型传输状态 HTTP " + status.group(1) : "模型传输事件，原文已隐藏";
        }
        if (SENSITIVE.matcher(message).find()) {
            return "日志包含敏感字段，原文已隐藏";
        }
        return LONG_ID.matcher(PiiPatterns.mask(message)).replaceAll("***").replace('\n', ' ').replace('\r', ' ');
    }
}
