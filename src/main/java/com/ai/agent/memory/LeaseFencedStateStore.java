package com.ai.agent.memory;

import com.ai.diagnostic.TurnTrace;
import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.RedisKeys;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.state.VersionedState;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.redis.state.RedisStateVersionSupport;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * 为 SDK 的 AgentState 写回增加会话租约校验。SDK 自身的版本 CAS 继续防止版本覆盖，
 * 租约令牌与写入在同一个 Redis 脚本校验，即使旧模型调用比新租约晚返回也无法提交。
 * @author ai-cs-platform
 */
@Component
@RequiredArgsConstructor
public class LeaseFencedStateStore implements MiddlewareBase {

    /** 与既有 RedisAgentStateStore 使用相同键布局，继续读写已持久化的状态。 */
    static final String KEY_PREFIX = "aics:agent:session:";
    private static final String PERMIT_ATTRIBUTE = LeaseFencedStateStore.class.getName();
    private static final String AGENT_STATE = "agent_state";
    private static final long LEASE_LOST = -2L;
    private static final DefaultRedisScript<Long> SAVE = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[4]) ~= ARGV[4] then return -2 end\n"
                    + RedisStateVersionSupport.SAVE_SCRIPT, Long.class);

    private final StringRedisTemplate redis;
    /** 本地执行句柄按对象身份绑定，供 SDK 切线程后的保存回调使用。Redis 租约才是所有权事实源。 */
    private final Map<AgentState, Permit> permits = Collections.synchronizedMap(new IdentityHashMap<>());

    /** 给一次 SDK 调用附上持有者令牌。调用方在所有退出路径上关闭凭证。 */
    public Permit open(RuntimeContext context, String leaseToken) {
        Permit permit = new Permit(leaseToken, TurnTrace.from(context));
        context.put(PERMIT_ATTRIBUTE, permit);
        return permit;
    }

    /** 在既有 SDK 状态存储外包裹业务写入约束，同时保留 SDK 的读、索引及历史键兼容能力。 */
    public AgentStateStore protect(AgentStateStore delegate) {
        return new ProtectedStore(delegate);
    }

    /** 先于恢复绑定当前 SDK 正在操作的状态对象，避免恢复或压缩更改消息列表影响持有者识别。 */
    @Override
    public int order() {
        return 6;
    }

    /** 每次推理前都检查执行仍持租约；保存时 Redis 会再次原子检查。 */
    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext context, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        if (context != null && context.get(PERMIT_ATTRIBUTE) instanceof Permit permit) {
            AgentState state = RuntimeContext.resolveAgentState(context, agent);
            if (state == null || !permit.token.equals(redis.opsForValue().get(leaseKey(context.getSessionId())))) {
                return Flux.error(new BizException(ErrorCode.SESSION_BUSY));
            }
            permit.bind(state);
            return next.apply(input).doOnError(InputTokenBudgetExceededException.class,
                    error -> permit.close());
        }
        return next.apply(input);
    }

    /** 混合分支有独立状态，使用所属主会话的同一个租约。 */
    private static String leaseKey(String sessionId) {
        int suffix = sessionId.indexOf(':');
        String root = suffix < 0 ? sessionId : sessionId.substring(0, suffix);
        return RedisKeys.sessionLease(Long.parseLong(root));
    }

    /** 临时持有当前调用的状态引用，确保保存线程拿到本次调用原始的租约令牌。 */
    public final class Permit implements AutoCloseable {
        private final String token;
        private AgentState state;
        private boolean closed;

        private final TurnTrace.Span parent;

        private Permit(String token, TurnTrace.Span parent) {
            this.parent = parent;
            this.token = java.util.Objects.requireNonNull(token, "会话租约令牌不能为空");
        }

        /** 注册只能发生在该调用仍有效时；迟到回调不能在关闭后重建绑定。 */
        private synchronized void bind(AgentState current) {
            if (closed) {
                throw new BizException(ErrorCode.SESSION_BUSY);
            }
            // SDK 在首个推理中间件前已追加一条本轮 USER。后续工具循环不可重复计为历史。
            if (state == null) {
                var check = parent.child("SHORT_TERM", "短期记忆 · 会话上下文");
                int count = current.getContext().size();
                int history = Math.max(0, count - 1);
                check.attr("messages", count).attr("historyMessages", history)
                        .finish("OK", history == 0 ? "未发现历史，检查冷恢复" : "复用历史 " + history + " 条");
            }
            if (state != null && state != current) {
                permits.remove(state, this);
            }
            state = current;
            permits.put(current, this);
        }

        /** 轮次离开 SDK 后清理当前调用引用，任何随后送达的未绑定保存会被拒绝。 */
        @Override
        public synchronized void close() {
            closed = true;
            if (state != null) {
                permits.remove(state, this);
            }
        }
    }

    /** 原样委托读和通用状态操作，只在 SDK 的数字业务会话快照保存入口执行租约写入保护。 */
    @RequiredArgsConstructor
    private final class ProtectedStore implements AgentStateStore {
        private final AgentStateStore delegate;

        /** SDK 持久化业务快照时，使用本次执行令牌和 SDK 原有的版本逻辑。 */
        @Override
        public long saveIfVersion(String user, String session, String key, State value, long version) {
            if (!AGENT_STATE.equals(key) || !isBusinessSession(session)) {
                return delegate.saveIfVersion(user, session, key, value, version);
            }
            Permit permit = value instanceof AgentState state ? permits.get(state) : null;
            if (permit == null) {
                throw new BizException(ErrorCode.SESSION_BUSY);
            }
            var write = permit.parent.child("STATE_SAVE", "短期记忆 · 写回 Redis")
                    .attr("messages", ((AgentState) value).getContext().size()).attr("priorVersion", version);
            try {
                long saved = saveState(user, session, key, value, version, permit);
                write.attr("savedVersion", saved).finish("OK", "会话状态已写回");
                return saved;
            } catch (RuntimeException failure) {
                write.finish("FAILED", failure instanceof BizException ? "会话租约或版本校验失败" : "会话状态写回异常");
                throw failure;
            }
        }

        /** 只在租约和版本同时有效时写入。 */
        private long saveState(String user, String session, String key, State value, long version, Permit permit) {
            String slot = KEY_PREFIX + user + "/" + session;
            String payload = slot + ":" + key;
            Long result = redis.execute(SAVE, List.of(payload, payload + ":ver", slot + ":_keys", leaseKey(session)),
                    JsonUtils.getJsonCodec().toJson(value), Long.toString(version), key, permit.token);
            // Harness 2.0.4 遇到普通 CAS 冲突默认会重试覆写。业务快照直接拒绝，保留较新的会话版本。
            if (result == null || result == LEASE_LOST || result == UNVERSIONED) {
                throw new BizException(ErrorCode.SESSION_BUSY);
            }
            return result.longValue();
        }

        /** 业务会话 ID 为数字，混合分支可带后缀；其他 SDK 内部会话保持框架原有语义。 */
        private boolean isBusinessSession(String session) {
            int suffix = session.indexOf(':');
            String root = suffix < 0 ? session : session.substring(0, suffix);
            return !root.isEmpty() && root.chars().allMatch(c -> c >= '0' && c <= '9');
        }

        /** 非版本化快捷入口同样经过租约校验。 */
        @Override public void save(String user, String session, String key, State value) {
            saveIfVersion(user, session, key, value, UNVERSIONED);
        }
        /** 保留 SDK 的乐观版本协议。 */
        @Override public boolean supportsVersioning() { return delegate.supportsVersioning(); }
        /** 从原 Redis 槽位读取版本化状态。 */
        @Override public <T extends State> VersionedState<T> getVersioned(String u, String s, String k, Class<T> type) {
            if (!AGENT_STATE.equals(k) || !isBusinessSession(s)) {
                return delegate.getVersioned(u, s, k, type);
            }
            var read = TurnTrace.current().child("STATE_LOAD", "短期记忆 · 读取 Redis");
            try {
                VersionedState<T> loaded = delegate.getVersioned(u, s, k, type);
                read.attr("priorVersion", loaded.version());
                if (loaded.value() instanceof AgentState state) {
                    read.attr("historyMessages", state.getContext().size());
                }
                read.finish("OK", loaded.isPresent() ? "命中会话状态" : "未找到版本化会话状态");
                return loaded;
            } catch (RuntimeException failure) {
                read.finish("FAILED", "会话状态读取异常");
                throw failure;
            }
        }
        /** 列表状态使用 SDK 原有存储语义；业务 AgentState 通过单值入口保存。 */
        @Override public void save(String u, String s, String k, List<? extends State> values) {
            delegate.save(u, s, k, values);
        }
        /** 从 SDK 存储读取指定状态。 */
        @Override public <T extends State> Optional<T> get(String u, String s, String k, Class<T> type) {
            return delegate.get(u, s, k, type);
        }
        /** 从 SDK 存储读取列表状态。 */
        @Override public <T extends State> List<T> getList(String u, String s, String k, Class<T> type) {
            return delegate.getList(u, s, k, type);
        }
        /** 检查 SDK 会话索引。 */
        @Override public boolean exists(String user, String session) { return delegate.exists(user, session); }
        /** 将明确的会话删除操作交给 SDK。 */
        @Override public void delete(String user, String session) { delegate.delete(user, session); }
        /** 将明确的状态删除操作交给 SDK。 */
        @Override public void delete(String u, String s, String key) { delegate.delete(u, s, key); }
        /** 列出 SDK 维护的会话索引。 */
        @Override public Set<String> listSessionIds(String user) { return delegate.listSessionIds(user); }
        /** 由 SDK 释放其连接资源。 */
        @Override public void close() { delegate.close(); }
    }
}
