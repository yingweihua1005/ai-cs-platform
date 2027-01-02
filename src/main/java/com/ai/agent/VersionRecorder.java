package com.ai.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 一次执行独占的版本记录器，所有并行分支共用一个轮内序列。独立于 Trace 节点容量与生命周期。
 * 只记录枚举、装配键和版本证据，禁止传入用户消息和工具参数。
 * @author ai-cs-platform
 */
public final class VersionRecorder {
    private static final String DECISION = "DECISION";
    private static final String KNOWLEDGE = "prompt.knowledge";
    private static final String PRIMARY = "model.primary";
    private static final String SMALL = "model.small";
    private final RuntimeManifest manifest;
    private final List<Attempt> attempts = new ArrayList<>();
    private final Map<String, RuntimeManifest.Component> dictionaries = new TreeMap<>();
    private int sequence;
    private boolean sealed;

    /** @param manifest 本次真实装配，封存时不再读取当前配置 */
    public VersionRecorder(RuntimeManifest manifest) {
        this.manifest = manifest;
    }

    /** @return 同一逻辑调用的重试共享序号，永不作为全局 ID。 */
    public synchronized Call call(String branch, int traceSeq, String stage, String... components) {
        return new Call(this, ++sequence, branch, traceSeq, stage, List.of(components));
    }

    /** 一个真正的模型请求、MCP 调用或规则检查。仅在传输层实际派发时分配尝试号。 */
    public static final class Call {
        private final VersionRecorder owner;
        private final int seq;
        private final String branch;
        private final int traceSeq;
        private final String stage;
        private final List<String> keys;
        private int count;

        /** @return 未开启采集的调用不分配存储。 */
        public static Call disabled() {
            return new Call(null, 0, "", 0, "", List.of());
        }

        /** 仅在本轮上下文内传播，分支来自服务端内部序号。 */
        private Call(VersionRecorder owner, int seq, String branch, int traceSeq, String stage, List<String> keys) {
            this.owner = owner;
            this.seq = seq;
            this.branch = branch;
            this.traceSeq = traceSeq;
            this.stage = stage;
            this.keys = keys;
        }

        /** @return 本次实际出站尝试，回调必须绑定该对象，不能取最近一次调用。 */
        public Attempt start() {
            if (owner == null) {
                return new Attempt(null, 0);
            }
            synchronized (owner) {
                if (owner.sealed) {
                    return new Attempt(null, 0);
                }
                Attempt item = new Attempt(this, ++count);
                owner.attempts.add(item);
                return item;
            }
        }
    }

    /** 只有受控回调可以提交观察值，落库后不再接受修改。 */
    public static final class Attempt implements AutoCloseable {
        private final Call call;
        private final int number;
        private String outcome;
        private com.ai.guard.GuardWordMatcher matcher;

        /** @param actual 本次守卫读取的不可变词库。延迟到封存时取正文，编码异常不干扰判定。 */
        public void dictionary(com.ai.guard.GuardWordMatcher actual) {
            if (call != null) {
                synchronized (call.owner) {
                    if (!call.owner.sealed && outcome == null) {
                        matcher = actual;
                        outcome = "LOADED";
                    }
                }
            }
        }
        private Map<String, String> dynamic = Map.of();

        /** @param call 所属调用，未启用时为空 */
        private Attempt(Call call, int number) {
            this.call = call;
            this.number = number;
        }

        /** 同步出站未正常返回时登记失败，已确认结果不会被覆盖。 */
        @Override
        public void close() {
            finish("FAILED");
        }

        /** @param status 真实调用结果，重复回调只接受首次 */
        public void finish(String status) {
            finish(status, Map.of());
        }

        /** @param external 受控外部版本号或缺失原因，不接受任意报文 */
        public void finish(String status, Map<String, String> external) {
            if (call != null) {
                synchronized (call.owner) {
                    if (!call.owner.sealed && outcome == null) {
                        outcome = status;
                        dynamic = Map.copyOf(external);
                    }
                }
            }
        }

        /** @return 只引用装配摘要，不复制模板或运行参数。 */
        private Observation row() {
            Map<String, String> refs = new TreeMap<>(dynamic);
            if (matcher != null) {
                var content = matcher.getVersionContent();
                call.owner.dictionaries.put(content.digest(), content);
                refs.put("guard.words", Long.toString(matcher.version()));
                refs.put(content.key(), content.digest());
            }
            // 只有启用知识能力的决策模板才拼接该段。供应商实际权重版本无法由端点别名证明。
            var components = call.owner.manifest.components();
            if (DECISION.equals(call.stage) && components.containsKey(KNOWLEDGE)) {
                refs.put(KNOWLEDGE, components.get(KNOWLEDGE).digest());
            }
            if (call.keys.contains(PRIMARY) || call.keys.contains(SMALL)) {
                refs.put("model.provider", "UNPINNED");
            }
            for (String key : call.keys) {
                var component = components.get(key);
                refs.put(key, component == null || component.digest() == null ? "UNKNOWN" : component.digest());
            }
            return new Observation(call.seq, number, call.stage, call.branch,
                    call.traceSeq > 0 ? call.traceSeq : null, outcome == null ? "UNKNOWN" : outcome,
                    RuntimeManifest.encode(refs));
        }
    }

    /** 数据库批写专用行，不向控制器透传。 */
    public record Observation(int callSeq, int attempt, String stage, String branch, Integer traceSeq,
                              String outcome, String evidence) { }

    /** @return 封存时按内容去重后的实际词库，随同一事务落库。 */
    public synchronized List<RuntimeManifest.Component> dictionaries() {
        return List.copyOf(dictionaries.values());
    }

    /** @return 关闭轮内采集，晚到回调不改变已封存的事实 */
    public synchronized List<Observation> seal() {
        sealed = true;
        return attempts.stream().map(Attempt::row).toList();
    }
}
