package com.ai.guard;

import java.util.List;

/**
 * 规则命中记录：一条规则在归一化文本上命中的最小信息（tasks §5.1）。
 *
 * <p><b>刻意不带命中区间</b>：剥离（SANITIZE）不靠这里的坐标，而是在净化阶段
 * 对净化文本重新执行 SUSPICIOUS 模式的 {@code replaceAll}——归一化（NFKC/去零宽/折叠空白）
 * 会改变偏移量，把归一化坐标映射回原文极易出错；重新匹配是确定性且无坐标换算风险的方案。
 *
 * @author ai-cs-platform
 */
public record GuardHit(String ruleId, RuleAction action) {
}
