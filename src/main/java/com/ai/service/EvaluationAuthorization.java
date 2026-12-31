package com.ai.service;

/**
 * 每次可能发生外部调用时，在专用部署核对受理时绑定的授权和会话租约。
 * @author ai-cs-platform
 */
public final class EvaluationAuthorization {
    private EvaluationAuthorization() {
    }

    /**
     * 传输入口不能用缺少诊断上下文作为跳过授权的理由。
     * @param required 是否为专用部署
     * @param permission 受理轮次的授权检查
     */
    public static void check(boolean required, Runnable permission) {
        if (permission != null) {
            permission.run();
        } else if (required) {
            throw new IllegalStateException("缺少本轮评测授权");
        }
    }
}
