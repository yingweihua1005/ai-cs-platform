package com.ai.diagnostic;

import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.HttpTransportFactory;
import io.agentscope.core.model.transport.OkHttpTransport;
import io.agentscope.core.model.transport.ProxyConfig;
import reactor.core.publisher.Flux;

/**
 * 装饰 SDK 的真实传输，沿用 SDK 的代理、连接、重试和取消语义。
 * @author ai-cs-platform
 */
public final class ModelTransport implements HttpTransport {
    private final HttpTransport delegate;
    private final boolean evaluation;
    private final String model;

    /** 与 OpenAIChatModel 2.0.4 的默认传输选择保持一致。 */
    public ModelTransport(ProxyConfig proxy, boolean evaluation, String model) {
        this.model = model;
        this.evaluation = evaluation;
        delegate = proxy == null ? HttpTransportFactory.getDefault()
                : OkHttpTransport.builder().config(HttpTransportConfig.builder().proxy(proxy).build()).build();
    }

    /** 主模型固定开启流式，其他协议原样委托。 */
    @Override
    public HttpResponse execute(HttpRequest request) {
        TurnTrace.current().authorize(evaluation);
        var attempt = TurnTrace.current().versionCall("SDK", "model.primary").start();
        try {
            var result = delegate.execute(request);
            attempt.finish("RETURNED");
            return result;
        } finally {
            attempt.finish("FAILED");
        }
    }

    /** 订阅时解析节点归属，避免共用同一个模型客户端时分支串报文。 */
    @Override
    public Flux<String> stream(HttpRequest request) {
        return Flux.deferContextual(context -> {
            TurnTrace.Span span = context.getOrDefault(TurnTrace.Span.class, null);
            if (span == null && evaluation) {
                throw new IllegalStateException("评测模型调用缺少轮次上下文");
            }
            if (span != null) {
                span.authorize(evaluation);
            }
            var attempt = span == null ? null : span.modelRequest(request.getBody());
            var usage = span == null ? null : span.evaluationCall(context.getOrDefault("aics.stage", "MAIN"), model);
            var call = context.<com.ai.agent.VersionRecorder.Call>getOrDefault(
                    com.ai.agent.VersionRecorder.Call.class, null);
            var observation = (call == null ? (span == null ? TurnTrace.current() : span)
                    .versionCall("SDK", "model.primary") : call).start();
            // 每次订阅对应 SDK 一次出站尝试，HTTP 流正常结束不代表业务答案正确。
            Flux<String> stream = Flux.defer(() -> delegate.stream(request))
                    .doOnComplete(() -> observation.finish("RETURNED"))
                    .doOnError(error -> observation.finish("FAILED"))
                    .doOnCancel(() -> observation.finish("CANCELLED"));
            if (usage != null) {
                stream = stream.doOnNext(usage::accept);
            }
            return attempt == null ? stream : stream.doOnNext(attempt::accept);
        });
    }

    @Override
    public void close() {
        delegate.close();
    }
}
