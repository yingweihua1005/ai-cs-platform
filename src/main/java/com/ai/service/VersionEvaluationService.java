package com.ai.service;

import com.ai.dto.VersionEvaluation.History;
import com.ai.dto.VersionEvaluation.Report;
import java.util.UUID;

/**
 * 版本中心的授权评测汇总。只按已观察到的装配读取，绝不创建、重试或重判评测。
 * @author ai-cs-platform
 */
public interface VersionEvaluationService {
    /**
     * 只读本地批次汇总，工作台关闭时仍可核对执行。
     * @param id 普通版本编号
     * @param page 从一开始的页号
     * @param size 每页条数
     * @return 同一实例执行时的配套批次
     */
    History history(long id, int page, int size);

    /**
     * 核验工作台实际试次与当前授权范围内的原始证据。
     * @param id 排查版本
     * @param run 排查批次
     * @param against 可选的对照版本
     * @param baseline 与对照版本成对出现的批次
     * @return 核验成功的汇总，任何一侧无权均整体拒绝
     */
    Report report(long id, UUID run, Long against, UUID baseline);
}
