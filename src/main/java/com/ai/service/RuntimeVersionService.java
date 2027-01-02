package com.ai.service;

import com.ai.agent.RuntimeManifest;
import com.ai.diagnostic.TurnTrace;
import com.ai.dto.VersionView;

/**
 * 智能体版本模块入口，受理绑定仅由执行线程调用，读取不依赖当前采集开关。
 * @author ai-cs-platform
 */
public interface RuntimeVersionService {
    /**
     * 在执行权确认后开始登记，失败告警并继续原业务。
     * @param turn 排查轮次号
     * @param manifest 当前通道不可变装配
     * @param ordinary 同实例的普通装配，评测轮次用它确定配套版本
     * @return 本轮结束时关闭的作用域，关闭采集或登记失败时为空
     */
    TurnTrace.Scope begin(long turn, RuntimeManifest manifest, RuntimeManifest ordinary);

    /**
     * 查询单轮或双轮比较，任一轮不可见时整体拒绝。
     * @param turn 排查轮次号
     * @param against 可选对照轮次号
     * @param page 页码，从一开始
     * @param size 每页行数
     * @return 当前权限内的一页版本投影
     */
    VersionView read(long turn, Long against, int page, int size);

    /**
     * 从历史轮次提取授权组件的完整内容或差异。
     * @param turn 排查轮次
     * @param against 对照轮次，可空
     * @param key 组件逻辑键
     * @return 已通过租户及正文权限验证的内容
     */
    com.ai.dto.ComponentView content(long turn, Long against, String key);
}
