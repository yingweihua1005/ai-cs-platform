package com.ai.agent.intent.v2;

import com.ai.common.PiiPatterns;
import com.ai.common.UserInputTag;
import com.ai.diagnostic.TurnTrace;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.ToolCallParam;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import reactor.core.publisher.Flux;
import static com.ai.agent.intent.v2.RouteDecision.RejectedException;

/**
 * 一次委派一个实例。SDK 推理线程与工具线程共享本分支的授权记录，结束即丢弃。
 * 每步最多批准一个只读调用，必须观察已核验的结果才能继续，永不回退到其他领域。
 * @author ai-cs-platform
 */
public final class DomainScope implements MiddlewareBase {
    private static final char LINE_END = '\n';
    private static final String TIMING_PREFIX = "[mcp-timing] ";
    private static final String KEY = DomainScope.class.getName();
    private final String target;
    private final String task;
    private final Map<String, DomainCatalog.Read> permissions;
    private final DiscoveredRead discovered;
    private final String approvedArguments;
    private final int limit;
    private final boolean direct;
    private final Runnable check;
    private final Set<String> used = new HashSet<>();
    private final Set<String> ids = new HashSet<>();
    private ToolUseBlock pending;
    private boolean dispatched;
    private boolean closed;
    private int rounds;

    /** 由平台绑定来源与目标，模型无权修改预算或撤销取消标记。 */
    DomainScope(String target, String task, Map<String, DomainCatalog.Read> permissions,
                DiscoveredRead discovered, int limit, ToolUseBlock approved, Runnable check) {
        this.discovered = discovered;
        this.approvedArguments = discovered == null ? null : approved.getContent();
        this.target = target;
        this.task = task;
        this.permissions = permissions;
        this.limit = limit;
        this.check = check;
        this.direct = approved != null;
        if (direct) {
            // 直调已由主 Agent 批次校验，原始业务参数仍在签名前复核。
            pending = approved;
            used.add(approved.getName());
        }
    }

    /** @return 子会话只接收当前目标和任务，不读取主会话。 */
    String instruction() {
        return UserInputTag.wrap("唯一授权对象：" + target + "\n本项任务：" + PiiPatterns.mask(task));
    }

    /** @param child 独立子会话，SDK 复制上下文时保留本次授权引用。 */
    void attach(RuntimeContext child) {
        child.put(KEY, this);
    }

    /** @return 业务工具只接受真实子会话的授权，主会话直调一律拒绝。 */
    public static DomainScope require(RuntimeContext context) {
        if (context.get(KEY) instanceof DomainScope scope) {
            return scope;
        }
        throw new RejectedException("MISSING_BRANCH");
    }

    /** 在 token 准入前收窄工具视图。 */
    @Override public int order() {
        return 1;
    }

    /** 每轮独立记录耗时与用量，末轮不给工具，防止触发 SDK 超迭代补答。 */
    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        return Flux.defer(() -> {
            var request = prepare(input);
            var span = TurnTrace.from(ctx).child("MODEL", "领域子 Agent 推理")
                    .attr("availableTools", request.tools().size()).attr("messages", request.messages().size());
            ctx.put("diagnostic.model", span);
            String code = String.valueOf((Object) ctx.get("aics.version.domain"));
            var version = span.versionCall("DOMAIN", "model.primary", "prompt.domain." + code,
                    "prompt.role." + code, "routing.domain." + code, "prompt.domain.constraint");
            return next.apply(request).doOnNext(event -> {
                if (event instanceof ModelCallEndEvent end && end.getUsage() != null) {
                    span.attr("input", end.getUsage().getInputTokens()).attr("output", end.getUsage().getOutputTokens());
                }
            }).doOnComplete(() -> span.finish("OK", "领域子 Agent 推理完成"))
                    .doOnError(error -> span.finish("FAILED", "领域子 Agent 推理失败"))
                    .doOnCancel(() -> span.finish("INTERRUPTED", "领域子 Agent 推理取消"))
                    .contextWrite(c -> c.put(TurnTrace.Span.class, span).put("aics.stage", "DOMAIN")
                            .put(com.ai.agent.VersionRecorder.Call.class, version));
        });
    }

    /** @return 本步未使用的已授权工具，参数集合限定为相同对象。 */
    synchronized ReasoningInput prepare(ReasoningInput input) {
        active();
        if (direct || pending != null || ++rounds > limit) {
            throw new RejectedException("BRANCH_BUDGET");
        }
        var visible = input.tools().stream().filter(t -> rounds < limit && permissions.containsKey(t.getName())
                && !used.contains(t.getName())).map(this::narrow).toList();
        return new ReasoningInput(input.messages(), visible, input.options());
    }

    /** @return 仅收窄已核验字段，平台注入的身份与跟踪字段不交给领域子 Agent。 */
    private ToolSchema narrow(ToolSchema original) {
        String field = permissions.get(original.getName()).field();
        var schema = new java.util.LinkedHashMap<>(original.getParameters());
        var parameter = new java.util.LinkedHashMap<String, Object>();
        var props = (Map<?, ?>) schema.get("properties");
        ((Map<?, ?>) props.get(field)).forEach((k, v) -> parameter.put(k.toString(), v));
        parameter.put("enum", java.util.List.of(target));
        schema.put("properties", Map.of(field, parameter));
        schema.put("required", java.util.List.of(field));
        schema.put("additionalProperties", false);
        return ToolSchema.builder().name(original.getName()).description(original.getDescription())
                .parameters(schema).strict(original.getStrict()).build();
    }

    /** 多项提议整体拒绝，下一步必须基于前一步的真实观察。 */
    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                    Function<ActingInput, Flux<AgentEvent>> next) {
        // 提议与授权分开记录。即使整批拒绝，也能定位选取动作和实际拒绝阶段。
        var parent = TurnTrace.from(ctx);
        Object source = ctx.get("diagnostic.model");
        for (var call : input.toolCalls()) {
            var choice = parent.child("CHOICE", call.getName());
            if (source instanceof TurnTrace.Span model && model.seq() > 0) {
                choice.attr("selectedBy", model.seq());
            }
            choice.selected(call.getId());
            choice.finish("OK", "领域子 Agent 选取工具");
        }
        var validation = parent.child("VALIDATE", "领域子 Agent 工具授权");
        try {
            if (input.toolCalls().size() != 1) {
                throw new RejectedException("BRANCH_BATCH");
            }
            approve(input.toolCalls().getFirst());
            validation.finish("OK", "已通过校验");
        } catch (RejectedException rejected) {
            validation.finish("FAILED", rejected.getMessage());
            return Flux.error(rejected);
        }
        return next.apply(input);
    }

    /** @param call 领域子 Agent 本步唯一动作。不能重复、换号、跨域、附加平台身份或省略预算检查。 */
    synchronized void approve(ToolUseBlock call) {
        active();
        var read = permissions.get(call.getName());
        if (rounds < 1 || rounds >= limit || read == null || pending != null || used.contains(call.getName())
                || call.getId() == null || call.getId().isBlank() || ids.contains(call.getId())
                || !Map.of(read.field(), target).equals(call.getInput())) {
            throw new RejectedException("BRANCH_NOT_APPROVED");
        }
        RouteRun.checkContent(call);
        ids.add(call.getId());
        used.add(call.getName());
        pending = call;
        dispatched = false;
    }

    /** 签名前按本步授权复核最终参数，拒绝重复发起。 */
    public synchronized void beforeRemote(String name, ToolCallParam param) {
        active();
        if (!matches(param) || dispatched || !pending.getName().equals(name)
                || !approvedInput(name, param)) {
            throw new RejectedException("REMOTE_NOT_APPROVED");
        }
        dispatched = true;
    }

    /** @return 对照批准时重建的 JSON，避免可变参数在授权后被替换，包括嵌套字段。 */
    private boolean approvedInput(String name, ToolCallParam param) {
        if (discovered == null) {
            return Map.of(permissions.get(name).field(), target).equals(param.getInput());
        }
        try {
            return approvedArguments.equals(param.getToolUseBlock().getContent())
                    && RouteRun.JSON.readValue(approvedArguments, Map.class).equals(param.getInput());
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new RejectedException("ARGUMENT_FORMAT");
        }
    }

    /** @return 工具和调用编号必须同时对应本步提议。 */
    private boolean matches(ToolCallParam param) {
        var call = param.getToolUseBlock();
        return pending != null && call != null && pending.getId().equals(call.getId())
                && pending.getName().equals(call.getName());
    }

    /** @return 只回喂脱敏且与本步对象和回执契约一致的内容。失败保留未完成状态，禁止提交。 */
    public ToolResultBlock verifyReceipt(ToolCallParam param, ToolResultBlock result) {
        return verifyReceipt(param, result, TurnTrace.current());
    }

    /** 只记录校验过程中的确定分支，不持久化业务编号、回执正文或异常信息。 */
    public synchronized ToolResultBlock verifyReceipt(ToolCallParam param, ToolResultBlock result,
                                                       TurnTrace.Span remote) {
        active();
        boolean accepted = result.getState() == ToolResultState.RUNNING || result.getState() == ToolResultState.SUCCESS;
        String reason = accepted ? "RECEIPT_SHAPE" : "REMOTE_ERROR";
        if (matches(param) && dispatched && accepted && !result.isSuspended()
                && result.getOutput() != null && result.getOutput().size() == 1
                && result.getOutput().getFirst() instanceof TextBlock text && text.getText() != null) {
            var read = permissions.get(pending.getName());
            String body = text.getText().strip();
            if (body.startsWith(TIMING_PREFIX) && body.indexOf(LINE_END) >= 0) {
                body = body.substring(body.indexOf(LINE_END) + 1).strip();
            }
            try {
                if (discovered != null) {
                    String safe = discovered.project(body);
                    pending = null;
                    return ToolResultBlock.text(UserInputTag.wrap(PiiPatterns.mask(safe)));
                }
                var data = RouteRun.JSON.readTree(body);
                if (data == null || !data.hasNonNull(read.receiptId())) {
                    reason = "RECEIPT_NO_ID";
                } else if (!target.equals(data.path(read.receiptId()).textValue())) {
                    reason = "RECEIPT_MISMATCH";
                } else if (data.path(read.receiptStatus()).asText("").isBlank()) {
                    reason = "RECEIPT_NO_STATUS";
                } else {
                    pending = null;
                    return ToolResultBlock.text(UserInputTag.wrap(PiiPatterns.mask(body)));
                }
            } catch (RejectedException invalid) {
                reason = invalid.getMessage();
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                reason = "RECEIPT_FORMAT";
            }
        } else if (!matches(param) || !dispatched) {
            reason = "RECEIPT_UNBOUND";
        }
        remote.attr("receiptCheck", reason);
        closed = true;
        return ToolResultBlock.error("无法核实本次查询结果。");
    }

    /** 仅收到真实回执并完成后续推理的分支可以提交。 */
    synchronized void finish() {
        active();
        boolean missingFollowUp = !direct && rounds <= used.size();
        if (pending != null || used.isEmpty() || missingFollowUp) {
            throw new RejectedException("UNVERIFIED_RESULT");
        }
        closed = true;
    }

    /** 每次进入推理或远端边界都要复核租约和取消。 */
    private void active() {
        if (closed) {
            throw new RejectedException("BRANCH_CLOSED");
        }
        check.run();
    }
}
