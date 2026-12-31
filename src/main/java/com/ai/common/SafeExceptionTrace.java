package com.ai.common;

import ch.qos.logback.classic.pattern.ThrowableHandlingConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;

/**
 * 保留异常类型、调用栈位置及因果关系，不写入可能含请求、SQL 参数或凭证的异常消息。
 * 有界遍历防止异常因果链构成循环。
 * @author ai-cs-platform
 */
public final class SafeExceptionTrace extends ThrowableHandlingConverter {
    private static final int MAX_CAUSES = 12;
    private static final int MAX_FRAMES = 8;
    private static final int MAX_LENGTH = 4096;

    /** 每个异常分别保留栈顶，避免外层框架堆栈耗尽内层定位预算。 */
    @Override
    public String convert(ILoggingEvent event) {
        var result = new StringBuilder();
        IThrowableProxy cause = event.getThrowableProxy();
        for (int i = 0; cause != null && i < MAX_CAUSES; i++) {
            result.append(cause.getClassName()).append('\n');
            var frames = cause.getStackTraceElementProxyArray();
            if (frames != null) {
                int budget = cause.getCause() == null ? MAX_FRAMES : MAX_FRAMES / 2;
                for (int j = 0; j < Math.min(budget, frames.length); j++) {
                    result.append(frames[j].getStackTraceElement()).append('\n');
                }
            }
            cause = cause.getCause();
        }
        return result.substring(0, Math.min(result.length(), MAX_LENGTH));
    }
}
