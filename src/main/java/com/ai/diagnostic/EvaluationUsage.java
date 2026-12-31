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
    private final Map<String, List<Call>> attempts = new TreeMap<>();

    private final Map<String, String> models = new TreeMap<>();

    /** 仅使用参与装配的端点参数，不含认证信息。 */
    public static String modelDigest(com.ai.config.AiCsProperties.Endpoint model) {
        try {
            return com.ai.common.EvaluationWire.digest(JSON.writeValueAsString(java.util.Arrays.asList(
                    model.getBaseUrl(), model.getModelId(), model.getMaxCompletionTokens(),
                    model.getReasoningEffort(), model.getMaxRetries(), model.getTimeoutMs())));
        } catch (java.io.IOException invalid) {
            throw new IllegalArgumentException("模型装配信息不可编码", invalid);
        }
    }

    /** 同一阶段中途改变配置必须保留漂移事实。 */
    public synchronized Call start(String stage, String model) {
        models.merge(stage, model, (first, current) -> first.equals(current) ? first : "CONFIG_DRIFT");
        return start(stage);
    }

    /** 只列真实调用阶段，未调用节点不推定已执行。 */
    public synchronized Map<String, String> versions() {
        return Map.copyOf(models);
    }

    /** 仅在授权成立后保留此次请求的计量位置。 */
    private synchronized Call start(String stage) {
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
                    record(prompt.longValue(), completion.longValue(), cache.isIntegralNumber() && cache.canConvertToLong()
                            ? cache.longValue() : null);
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
                cached = cache == null || cache < 0 || cache > in ? null : cache;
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
