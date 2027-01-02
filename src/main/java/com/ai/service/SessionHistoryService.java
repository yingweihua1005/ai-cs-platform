package com.ai.service;

import com.ai.dto.SessionHistory;

/**
 * 控制台历史查询契约。同步幂等，归属取请求上下文，存储故障向上抛出。
 * @author ai-cs-platform
 */
public interface SessionHistoryService {
    /**
     * 分页查看本人会话，关闭的会话也供查阅。
     * @param page 从 1 开始的页号
     * @return 本人有消息的会话，最近活动在前
     */
    SessionHistory.Page<SessionHistory.Summary> sessions(int page);

    /**
     * 校验所选会话的归属，倒取一页问答后按正序展示。
     * @param sessionId 所选会话
     * @param before 更早消息的排他上界，首次不传
     * @return 本页问答，不属于当前用户时统一报资源不存在
     */
    SessionHistory.History history(long sessionId, Long before);

    /**
     * 按时间读取当前账号的反馈，包含较早会话的延迟反馈。
     * @param since 起始时间，Unix 毫秒
     * @param page 一起始页号
     * @return 本人的反馈页
     */
    SessionHistory.Page<SessionHistory.Feedback> feedback(long since, int page);
}
