package com.ai.agent;

import com.ai.config.AiCsProperties;
import com.ai.dto.ModelCallResult;
import com.ai.dto.ModelMessage;
import com.ai.dto.ModelUsage;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.transport.ProxyConfig;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.redis.RedisDistributedStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * AgentScope Java 2 的 HarnessAgent 运行时——本项目对话主链路的**唯一**模型执行入口。
 *
 * <p><b>架构定位</b>（CONSTITUTION / design.md §1 既定，不可绕过）：本平台是商用智能体，
 * Agent 能力一律走 AgentScope Java 2 的 HarnessAgent，不自造裸 HTTP 模型调用。
 * HarnessAgent 是包裹 {@code ReActAgent} 的 harness 层，额外提供 workspace / skill /
 * subagent / plan-mode / MCP 编排，且**在 call 之间无状态、可安全作为单例并发服务多用户**，
 * 靠 (userId, sessionId) 隔离会话状态——这正是多 Pod 部署需要的语义。
 *
 * <p><b>多实例</b>：通过 {@link RedisDistributedStore} 把 agent 会话状态（stateStore）、
 * 消息总线（messageBus）、异步工具注册表放到 Redis，多个 Pod 共享同一份状态，
 * 不使用 JVM 进程内内存承载跨请求状态（CONSTITUTION §5）。
 *
 * <p><b>流式</b>：用 {@code streamEvents(Msg)} 的细粒度 {@code AgentEvent} 流（2.0 推荐 API，
 * 旧的 {@code stream()} 已废弃）。逐片把 {@link TextBlockDeltaEvent#getDelta()} 推给 deltaSink，
 * 由轮次层转成 SSE；终态从 {@link AgentResultEvent#getResult()} 收敛完整答复。
 *
 * <p><b>降级</b>：主模型走 Builder 的 {@code fallbackModel} 挂小模型（AgentScope 原生降级），
 * 全失败时返回配置兜底话术并标记 FALLBACK——调用方据此落失败终态，不把兜底当成功。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HarnessAgentRuntime {

    private final AiCsProperties properties;

    /** Spring Boot 的 Redis 连接属性（spring.data.redis），避免重复造配置。 */
    private final RedisProperties redisProperties;

    /** 单例 HarnessAgent：call 间无状态，按 (userId, sessionId) 隔离，多线程安全。 */
    private HarnessAgent agent;

    /** Redis 分布式存储：多个 Pod 共享会话状态。 */
    private redis.clients.jedis.JedisPooled jedis;

    /** 系统提示词：R1 最小版；后续输入守卫 / 上下文记忆组在此扩展。 */
    private static final String SYSTEM_PROMPT = "你是一个专业的智能客服助手。"
            + "回答要准确、简洁、礼貌。不知道的信息不要编造，如实说明。";

    /**
     * 装配 HarnessAgent：OpenAIChatModel（主）+ fallbackModel（小）+ RedisDistributedStore。
     *
     * <p>密钥只从配置读取、不打印；代理按端点配置（境内主模型必须走代理，实测直连 502）。
     */
    @PostConstruct
    public void init() {
        AiCsProperties.Model model = properties.getModel();
        OpenAIChatModel primary = buildModel(model.getPrimary(), false);
        OpenAIChatModel fallback = buildModel(model.getSmall(), true);

        // Redis 分布式状态：key 前缀与平台其它键隔离
        jedis = new redis.clients.jedis.JedisPooled(
                "redis://" + redisProperties.getHost() + ":" + redisProperties.getPort());
        RedisDistributedStore store = RedisDistributedStore.fromJedis(jedis, "aics:agent:");

        // 远程文件系统（多实例红线）：内置记忆工具 memory_save/memory_search 写的 MEMORY.md、
        // 每日台账 memory/YYYY-MM-DD.md、会话 transcript 等 workspace 文件全部落 Redis 共享存储，
        // 而不是默认的本地磁盘（.agentscope/workspace）。不配这条，多 Pod 下 Pod A 存的记忆
        // Pod B 读不到，内置记忆直接失效。
        // 隔离粒度 USER：workspace 按 RuntimeContext.userId 命名空间隔离——我们的 userId 是
        // "tenantId:userId"（见 streamPrimary），天然带租户隔离；同一用户跨会话共享记忆。
        RemoteFilesystemSpec filesystem = new RemoteFilesystemSpec(store.baseStore())
                .isolationScope(IsolationScope.USER);

        // 上下文压缩（主流做法：token 预算 + 摘要替换旧历史 + 保留带）：
        // SDK 默认是"动态触发"（模型上报窗口则 contextWindow-20k，否则 fallback 160k token 或
        // 50 条消息）——对客服场景等于接近爆窗才压，token 成本先涨上去。显式定预算：
        //   触发 32k token（客服单轮会话通常远小于此，触发即压缩）
        //   保留带 keepTokens 8k（压缩后原样保留最近 8k token 的消息，答复连贯性依赖它）
        //   摘要模型不指定（null=用主模型）：压缩摘要要吃下 32k 历史，agnes-2.5-flash 窗口
        //   未知不敢用；后续如验证小模型窗口足够，可切小模型降成本。
        CompactionConfig compaction = CompactionConfig.builder()
                .triggerTokens(32_000)
                .keepTokens(8_000)
                .build();

        // maxIters 用 AgentScope 保守默认 10：限制 ReAct 循环上限，防止工具调用失控打爆 token。
        agent = HarnessAgent.builder()
                .name("ai-cs-agent")
                .description("公司级智能客服智能体")
                .sysPrompt(SYSTEM_PROMPT)
                .model(primary)
                .fallbackModel(fallback)
                .distributedStore(store)
                .filesystem(filesystem)
                .compaction(compaction)
                .maxIters(10)
                .build();

        log.info("HarnessAgent 装配完成：primary={} fallback={} distributedStore=Redis "
                        + "filesystem=Remote(USER) compaction=trigger32k/keep8k",
                model.getPrimary().getModelId(), model.getSmall().getModelId());
    }

    /**
     * 关闭 Redis 连接池（应用停机时释放）。
     */
    @PreDestroy
    public void destroy() {
        if (jedis != null) {
            try {
                jedis.close();
            } catch (Exception e) {
                log.warn("关闭 Jedis 连接池异常：{}", e.getClass().getSimpleName());
            }
        }
    }

    /**
     * 按端点配置构建 OpenAI 兼容模型。
     *
     * @param ep       端点配置
     * @param shortBudget 是否用短超时预算（小模型旁路）
     * @return AgentScope 的模型实例
     */
    private OpenAIChatModel buildModel(AiCsProperties.Endpoint ep, boolean shortBudget) {
        OpenAIChatModel.Builder builder = OpenAIChatModel.builder()
                .modelName(ep.getModelId())
                .apiKey(ep.getApiKey())
                .baseUrl(ep.getBaseUrl().replaceAll("/+$", ""))
                .stream(true)
                .generateOptions(GenerateOptions.builder()
                        // 必须用 maxCompletionTokens（映射为 OpenAI max_completion_tokens）。
                        // maxTokens 会发 max_tokens，gpt-6-luna 等 reasoning 型模型返回
                        // 400 "Unsupported parameter"，导致每轮都降级到小模型。
                        .maxCompletionTokens(ep.getMaxCompletionTokens())
                        // reasoning 模型 + function tools 在 chat/completions 上 400：
                        // 显式置 none（见 AiCsProperties.Endpoint.reasoningEffort 注释）。
                        // 留空不发，小模型等非 reasoning 端点不受影响。
                        .reasoningEffort(ep.getReasoningEffort() == null || ep.getReasoningEffort().isBlank()
                                ? null : ep.getReasoningEffort())
                        .build());
        if (ep.getProxyHost() != null && !ep.getProxyHost().isBlank()) {
            builder.proxy(ProxyConfig.http(ep.getProxyHost(), ep.getProxyPort()));
        }
        // timeoutMs 由 SDK 的 HTTP transport 使用；此处不强行注入，避免与 SDK 默认冲突。
        // shortBudget 仅作为语义标记，后续按端点细化 timeout 时在此扩展。
        return builder.build();
    }

    /**
     * 流式调用 Agent：逐片推 delta，收敛完整答复。
     *
     * <p><b>会话隔离（商用红线）</b>：必须把真实的 {@code (租户, 用户, 会话)} 作为
     * {@link RuntimeContext} 传入。AgentScope 的单参重载 {@code streamEvents(Msg)} 内部使用
     * {@code RuntimeContext.empty()}，sessionId 会回落到 agent 名——那等于**全平台共用一个会话槽**，
     * 不同租户/用户的对话上下文会互相串。这正是 R1 初版遗留的缺陷，此处修正。
     *
     * <p>userId 拼上租户号：AgentScope 只按 (userId, sessionId) 二元组隔离，而不同租户的
     * 自增 userId / sessionId 可能重复，拼租户前缀后才全局唯一。
     *
     * @param tenantId  租户 ID
     * @param userId    用户 ID（租户内唯一）
     * @param sessionId 会话 ID（租户内唯一）
     * @param messages  对话消息（R1 只用最后一条 user 消息；历史由 Agent 会话状态承载）
     * @param deltaSink 增量回调
     * @return 完整答复与计量
     */
    public ModelCallResult streamPrimary(long tenantId, String userId, long sessionId,
                                         List<ModelMessage> messages, Consumer<String> deltaSink) {
        String userText = messages == null || messages.isEmpty() ? "" : messages.get(messages.size() - 1).getContent();
        //把租户id也拼上，确保 userId 唯一
        String userKey = tenantId + ":" + userId;
        String sessionKey = String.valueOf(sessionId);

        StringBuilder full = new StringBuilder();
        String finishReason = "stop";
        try {
            Msg userMsg = new UserMessage(userText == null ? "" : userText);
            // 构建运行时上下文，带租户/会话隔离的 RuntimeContext
            RuntimeContext ctx = RuntimeContext.builder()
                    .userId(userKey)
                    .sessionId(sessionKey)
                    .build();
            //Agent 整个执行过程的事件流，传入本轮用户消息（userMsg）和会话上下文，
            //只是创建了一个 Flux 对象（冷流）：把 userMsg、ctx、执行计划包起来，零网络调用

            Flux<AgentEvent> events = agent.streamEvents(userMsg, ctx);
        //这一刻：才开始执行模型调用和mcp tool调用；toIterable() 第一次拉取时才触发订阅，这时 SDK 才发起第一次对模型的 HTTP 请求
         //模型请求、MCP 调用、工具执行，全部被“压”在 for 循环里
            for (AgentEvent event : events.toIterable()) { // ← 订阅发生在这里
                if (event instanceof TextBlockDeltaEvent delta) {
                    String piece = delta.getDelta();
                    if (piece != null && !piece.isEmpty()) {
                        full.append(piece);// // ① 攒完整文本（服务端留档用）
                        deltaSink.accept(piece);// ② 推增量文本给客户端 ； 触发上面的 lambda → sendDelta → 推给浏览器
                    }
                } else if (event instanceof AgentResultEvent result) {
                    Msg msg = result.getResult();
                    if (msg != null && msg.getTextContent() != null && !msg.getTextContent().isEmpty()) {
                        // 用终态消息校正完整文本（delta 可能因思考块等出现空档）
                        String finalText = msg.getTextContent();
                        if (!finalText.equals(full.toString())) {
                            full.setLength(0);
                            full.append(finalText);
                        }
                    }
                }
            }
            if (full.length() == 0) {
                // 思考型模型可能 content 为空：按配置兜底，落 FALLBACK（不伪造成功）
                String fallback = properties.getModel().getFallbackText();
                deltaSink.accept(fallback);
                return new ModelCallResult(fallback, null, "FALLBACK");
            }
            return new ModelCallResult(full.toString(), new ModelUsage(), finishReason);
        } catch (Exception e) {
            log.error("HarnessAgent 调用异常：{}", e.getClass().getSimpleName(), e);
            String fallback = properties.getModel().getFallbackText();
            deltaSink.accept(fallback);
            return new ModelCallResult(fallback, null, "FALLBACK");
        }
    }
}
