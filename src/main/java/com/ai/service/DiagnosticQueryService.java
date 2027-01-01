package com.ai.service;

import com.ai.dto.DiagnosticView;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/**
 * 内部账号只读诊断入口，不接受客户端自报的租户或用户。
 * @author ai-cs-platform
 */
public interface DiagnosticQueryService {
    /**
     * 登录通道检查，兼容旧版面板。
     * @return 当前主体能否查看诊断
     */
    boolean available();
    /**
     * 当前租户的管理会话分页。
     * @param sessionId 会话编号
     * @param turnId 轮次编号
     * @param status 目标状态
     * @param q 脱敏摘要关键词
     * @param days 时间窗口天数
     * @param page 从一开始的页码
     * @param size 每批最大条数
     * @return 按时间倒序的会话摘要
     */
    List<DiagnosticView> sessions(Long sessionId, Long turnId, String status, String q, int days, int page, int size);
    /**
     * 历史轮次分页。
     * @param sessionId 会话编号
     * @param page 从一开始的页码
     * @param size 每批最大条数
     * @return 指定会话内的轮次摘要
     */
    List<DiagnosticView> turns(long sessionId, int page, int size);
    /**
     * 脱敏链路详情。
     * @param turnId 轮次编号
     * @return 租户内轮次详情，越权或缺失统一不可见
     */
    DiagnosticView detail(long turnId);

    /**
     * 按执行序号读取当前主体的模型消息。
     * @param turnId 本人轮次
     * @param seq 模型节点编号
     * @return 调试时按发送顺序排列的模型消息，无原文时为空数组
     */
    JsonNode messages(long turnId, int seq);

    /**
     * 读取本轮所属会话最近一次蒸馏调用。
     * @param turnId 本人轮次
     * @param seq 蒸馏节点编号
     * @return 临时调试原文或空数组
     */
    JsonNode distillationMessages(long turnId, int seq);
}
