package com.ai.service;

import com.ai.dto.TurnSubmitRequest;
import com.ai.dto.TurnSubmitResponse;

/**
 * 轮次业务服务接口：提交一次提问（一个轮次）并异步执行（tasks 2.x）。
 *
 * <p><b>分层规范</b>：Controller 只依赖本接口，不感知实现；业务逻辑全部在
 * {@link com.ai.service.impl.TurnServiceImpl}（含幂等、会话校验、租约、限流、
 * 异步模型执行与事件推送）。实现类才允许依赖 Repository。
 *
 * @author ai-cs-platform
 */
public interface TurnService {

    /**
     * 提交轮次：校验身份 → 限流 → 幂等 → 会话 → 落库 PENDING → 提交异步执行 → 立即返回 turnId。
     *
     * <p>身份只从 TenantContext 读（认证过滤器注入），不信任请求体里的身份字段。
     *
     * @param request 提交请求（消息内容 + 幂等键 + 可选会话 ID）
     * @return 轮次 ID、所属会话与当前状态
     */
    TurnSubmitResponse submit(TurnSubmitRequest request);

    /**
     * 仅供受理事务使用，提交后由调用方触发实际派发。
     * @param request 原始问题
     * @param admission 受理快照与派发回调，普通问答为空
     * @return 初始轮次引用
     */
    TurnSubmitResponse submitEvaluation(TurnSubmitRequest request, EvaluationService.Admission admission);
}
