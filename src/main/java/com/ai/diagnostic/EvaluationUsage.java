package com.ai.diagnostic;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import lombok.extern.slf4j.Slf4j;

/**
 * 轮内请求计量。每次真实传输前登记，回调只补充一次；当前轮结束后只保存签名统计。
 * @author ai-cs-platform
 */
@Slf4j
public final class EvaluationUsage {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PARTIAL = "PARTIAL";
    private static final String COMPLETE = "COMPLETE";
    private static final String USAGE = "usage";
    private static final String PREFIX = "data:";
    private final Runnable authorize;
    private final Map<String, List<Call>> attempts = new TreeMap<>();

    /** 使用受理时显式传入的授权检查器，避免依赖执行线程的身份。 */
    public EvaluationUsage(Runnable authorize) {
        this.authorize = authorize;
    }

    /** 仅在授权成立后保留此次请求的计量位置。 */
    public synchronized Call start(String stage) {
        authorize.run();
        Call call = new Call();
        attempts.computeIfAbsent(stage, ignored -> new ArrayList<>()).add(call);
        return call;
    }

    /** 单次传输的受控统计，不保存消息、参数或模型输出。 */
    public static final class Call {
        private Long input;
        private Long output;
        private Long cached;

        /** SDK 分片里仅解析供应商明确返回的 usage 节点，缺报和格式错误均不可当作零。 */
        public void accept(String line) {
            if (line == null || !line.contains(USAGE)) {
                return;
            }
            try {
                var usage = JSON.readTree(line.startsWith(PREFIX) ? line.substring(PREFIX.length()) : line).path(USAGE);
                var prompt = usage.path("prompt_tokens");
                var completion = usage.path("completion_tokens");
                var cache = usage.at("/prompt_tokens_details/cached_tokens");
                if (prompt.isIntegralNumber() && completion.isIntegralNumber()
                        && prompt.canConvertToInt() && completion.canConvertToInt()) {
                    record(prompt.longValue(), completion.longValue(), cache.isIntegralNumber() ? cache.longValue() : null);
                }
            } catch (java.io.IOException malformed) {
                log.warn("评测调用计量分片无法解析，保留缺报记录");
            }
        }

        /** 重复上报不累加；只在输入输出均有效时计为已报告。 */
        public synchronized void record(Long in, Long out, Long cache) {
            if (input == null && in != null && out != null && in >= 0 && out >= 0) {
                input = in;
                output = out;
                cached = cache;
            }
        }
    }

    /** 输出分阶段计量和全轮总计，部分缺报仅展示已知小计。 */
    public synchronized Map<String, Object> snapshot() {
        var total = totals(attempts.values().stream().flatMap(List::stream).toList());
        var stages = new ArrayList<Map<String, Object>>();
        attempts.forEach((stage, calls) -> {
            var item = totals(calls);
            item.put("stage", stage);
            stages.add(item);
        });
        total.put("stages", stages);
        return total;
    }

    /** 分母取自真实传输尝试数，不从账本回推。 */
    private Map<String, Object> totals(List<Call> calls) {
        int reported = 0;
        long input = 0;
        long output = 0;
        long cached = 0;
        boolean cacheKnown = true;
        for (Call call : calls) {
            synchronized (call) {
                if (call.input == null) {
                    continue;
                }
                reported++;
                input += call.input;
                output += call.output;
                if (call.cached == null) {
                    cacheKnown = false;
                } else {
                    cached += call.cached;
                }
            }
        }
        var data = new TreeMap<String, Object>();
        data.put("calls", calls.size());
        data.put("reported", reported);
        data.put("state", calls.isEmpty() ? "NOT_APPLICABLE" : reported == calls.size() ? COMPLETE : PARTIAL);
        if (reported > 0) {
            data.put("input", input);
            data.put("output", output);
            data.put("cached", cacheKnown ? cached : null);
        }
        return data;
    }
}
