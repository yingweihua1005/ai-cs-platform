package com.ai.dto;

import java.util.List;
import java.util.Map;

/**
 * 版本面板的脱敏响应。轮次号按字符串传输，避免浏览器损失精度。
 * @author ai-cs-platform
 */
public record VersionView(Header current, Header against, List<Difference> components,
                          List<Call> calls, int page, int size, int componentCount, int callCount, boolean contentReadable) {
    /** 不返回内部绑定与租户编号。 */
    public record Header(String turnId, String manifestId, String coverage, String format) { }

    /** 分开展示装配变化与真实调用路径，证据不全时禁止断言从未执行。 */
    public record Difference(String key, Side left, Side right, String configuration, String execution) { }

    /** observation 保存同一组件在一轮内实际观察到的全部不同版本。 */
    public record Side(String digest, String source, String revision, List<String> observed, int count,
                       Integer firstCall) { }

    /** 只返回服务端受控的引用和状态。 */
    public record Call(int callSeq, int attempt, String stage, String branch, Integer traceSeq,
                       String outcome, Map<String, String> evidence) { }
}
