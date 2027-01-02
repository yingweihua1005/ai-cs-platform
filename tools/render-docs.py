#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
OpenSpec 工件 → 可分享 HTML 渲染器（零第三方依赖，仅用 Python 标准库）。

为什么需要它
------------
SDD 模式下，``openspec/`` 下的 Markdown 是**唯一事实源**（机器可校验、进版本库、
可被 openspec validate 检查）。但 Markdown 不适合直接发给团队通读，
所以额外产出一份自包含 HTML 供阅读与分享。

单向生成原则（重要）
--------------------
HTML 永远由本脚本从 Markdown 生成，**禁止手工编辑 HTML**。
手工改 HTML 会制造第二份事实源，正是 SDD 要防止的 spec drift。
需要改内容 → 改 Markdown 工件 → 重新执行本脚本。

用法
----
    python3 tools/render-docs.py            # 生成 docs/ 下三份 HTML
    python3 tools/render-docs.py --check    # 只校验 Markdown 与 HTML 是否同步，不写文件

产物
----
    docs/R1-导读.html            <- overview.md + proposal.md（讲解入口）
    docs/R1-需求文档.html        <- proposal.md + specs/*/spec.md
    docs/R1-技术实现方案.html    <- design.md + tasks.md
    docs/R1-上下文与记忆方案.html <- design-context-memory.md（§4 详细方案）
    docs/短期记忆实现-团队分享.html <- short-term-memory-sharing.md（源码走读）
    docs/R1-压缩收益守卫方案.html <- design-4.2-guard.md + test-report-4.2.md
    docs/R1-M2长期记忆方案.html   <- design-m2-long-term-memory.md + test-report-m2.md
    docs/R1-M3会话蒸馏方案.html   <- design-m3-session-distillation.md + test-report-m3.md
    docs/R1-M4全量回归报告.html   <- test-report-m4.md
    docs/R1-输入守卫方案.html     <- design-input-guard.md
    docs/工程宪法.html           <- CONSTITUTION.md

支持的 Markdown 语法（覆盖本仓库工件实际用到的全部语法）
--------------------------------------------------------
标题（#~######）、段落、引用块（>）、围栏代码块（```lang）、
表格（| a | b | + 分隔行）、无序/有序列表（含缩进续行与一级嵌套）、
任务复选框（- [ ] / - [x]）、水平线、行内 code / **bold** / *italic* / [text](url)。
围栏语言为 ``svg`` 时原样输出内联 SVG（图也进事实源，不是孤立文件）。
另外对 OpenSpec 规格做了语义增强：
``### Requirement:`` 渲染为需求卡、``#### Scenario:`` 渲染为验收场景块、
``**GIVEN** / **WHEN** / **THEN**`` 列表项按关键字着色。
"""

import argparse
import datetime
import html
import os
import re
import sys

# ---------------------------------------------------------------------------
# 路径常量：全部相对仓库根解析，避免在别的目录执行时写错位置
# ---------------------------------------------------------------------------
REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CHANGE_DIR = os.path.join(REPO_ROOT, "openspec", "changes", "r1-core-agent-loop")
DOCS_DIR = os.path.join(REPO_ROOT, "docs")

# capability 展示顺序：与 proposal.md 的 Capabilities 列表保持一致，
# 保证「需求文档」阅读顺序 = 依赖顺序（鉴权 → 轮次 → 流式 → 模型 → 记忆 → 守卫 → 工具 → 渠道 → 可观测 → 高可用）
SPEC_ORDER = [
    "tenant-auth",
    "chat-turn",
    "streaming-sse",
    "model-gateway",
    "context-memory",
    "input-guard",
    "tool-calling",
    "wecom-channel",
    "observability-baseline",
    "multi-instance-ha",
    "web-console",  # 追加在末尾，保留已发布章节的锚点编号。
]

# 需求文档 = 提案 + 全部增量规格
REQUIREMENT_PARTS = [("proposal.md", "提案（Why / What Changes / Impact / 非功能需求）")] + [
    (os.path.join("specs", name, "spec.md"), "增量规格：%s" % name) for name in SPEC_ORDER
]

# 技术实现方案 = 设计 + 任务
DESIGN_PARTS = [
    ("design.md", "技术设计（架构 / 数据模型 / 关键链路 / 多实例语义 / 测试策略 / 风险）"),
    ("tasks.md", "任务清单（可执行、可追溯到验收场景）"),
]

# §4 上下文与记忆详细方案：独立成篇（D1~D4 决策 + M1~M4 分解 + E2E 矩阵太长，
# 塞进 R1-技术实现方案.html 会冲淡总体设计的可读性），但仍是同一份 Markdown 事实源。
CONTEXT_MEMORY_PARTS = [
    ("design-context-memory.md", "§4 上下文与记忆（详细方案：决策记录 / 分阶段实现 / E2E 矩阵）"),
]

# 4.2 压缩收益守卫：独立方案（对 D1「SDK 已等价」判断的修正，待用户确认）
COMPACTION_GUARD_PARTS = [
    ("design-4.2-guard.md", "4.2 压缩收益守卫（接入点 / 三道守卫 / 多实例计数 / E2E 矩阵）"),
    ("test-report-4.2.md", "4.2 自测报告（真实 E2E 证据 / 单测 / 未验证边界）"),
]

# M2 长期记忆：技术方案（待用户确认）
M2_MEMORY_PARTS = [
    ("design-m2-long-term-memory.md", "M2 长期记忆（事实源 / ES 向量召回 / 补偿 / 查看界面 / 待拍板项）"),
    ("test-report-m2.md", "M2 自测报告（真实 E2E 证据 / 缺陷修复 / 未验证边界）"),
]

# M3 会话蒸馏与摘要：技术方案 + 自测报告
M3_DISTILLATION_PARTS = [
    ("design-m3-session-distillation.md", "M3 会话蒸馏与摘要（核心概念与机制边界 / 触发机制 / 小模型结构化蒸馏 / 幂等 / 多实例 / 决策点含 D-M3-10）"),
    ("test-report-m3.md", "M3 自测报告（真实 E2E 9 项判据 / 实现期 5 个真实缺陷 / 未验证边界 / 数据清理）"),
]

# M4 全量回归（tasks 4.6）：五项判据 + 双实例同一会话上下文一致 + 注释规范落地
M4_REGRESSION_PARTS = [
    ("test-report-m4.md", "M4 全量回归自测报告（4.6 五项判据真实 E2E / 双实例上下文一致 / 注释规范落地 / 未通过项如实标注 / 实现类清单）"),
]

# §5 输入守卫：技术方案 + 自测报告
INPUT_GUARD_PARTS = [
    ("design-input-guard.md", "§5 输入守卫（概念与机制边界 / 三级判定 / 语义复核 / 结构隔离 / 输出打码 / 多实例 / 决策点 D-G-1~6）"),
    ("test-report-m5.md", "§5 自测报告（七项 E2E 真实证据 / 实现期 2 个真实缺陷 / 边界如实标注 / 实现代码清单）"),
]

# §5 增量：守卫增强 + 内容安全（D-GM-1~5 已拍板并实现，报告随方案同页）
GUARD_ENHANCEMENT_PARTS = [
    ("design-guard-enhancement.md", "守卫增强 + 内容安全（现状缺口逐条证据 / 内容类目 / 复核类目化 / 多轮窗口 / 输出复检 / 红队语料评测 / 决策点 D-GM-1~4）"),
    ("test-report-m6.md", "守卫增强自测报告（§13 矩阵 11 场景真实证据 / 实现期 3 个真实缺陷 / 边界如实标注 / 数据清理回基线）"),
]

# 意图识别行业调研：纯调研工件（回答「主流商用平台怎么做意图识别」），
# 不含实现拍板；若立项做意图识别，另行走 SDD 流程（spec 增量 + design 文档）。
INTENT_RESEARCH_PARTS = [
    ("research-intent-recognition.md", "意图识别行业调研（五平台机制拆解 / 通用构件 / 路线对比 / 本工程映射）"),
]

# R3 意图路由与多智能体编排：需求（proposal + specs）与技术方案（design + tasks）。
# 提案阶段工件：状态待确认，确认后才进入实现；实现报告实现期再追加本节。
R3_MULTI_AGENT_REQUIREMENT_PARTS = [
    ("r3:proposal.md", "提案（Why / What Changes / 完成定义 / 真实依赖 / 非功能需求）"),
    ("r3:specs/intent-routing/spec.md", "意图路由规格（多标签识别 / 槽位回写 / 补判 / 寒暄安全线 / 双路抽取 / 落库 / 开关）"),
    ("r3:specs/agent-orchestration/spec.md", "编排规格（领域白名单 / 无派活权 / 并行编排 / 分支超时降级 / 槽位门 / 流式 / 落库 / 多实例）"),
]

R3_MULTI_AGENT_DESIGN_PARTS = [
    ("r3:design.md", "技术方案（总体形态 / 领域划分 / 槽位 6 项机制 / 降级矩阵 / 多实例语义 / 对比表 / 配置清单）"),
    ("r3:tasks.md", "任务清单（7 组 33 条 · 每条判据可机械验证 · 横切门禁每组重跑）"),
    ("r3:test-report-r3.md", "E2E 测试报告（6.1~6.6 验收矩阵 / 已知边界 / 多实例语义 / 单测回归）"),
]

# 导读：讲解性工件，放 change 根目录（实测 openspec archive 会随变更留档，但不进主规格）。
# 这样讲解内容不污染 spec.md 的契约结构，避免「四不像」。
OVERVIEW_PARTS = [
    ("overview.md", "R1 导读（一页纸 / 能力地图 / 用户旅程 / 设计取舍 / 阅读路径）"),
    ("proposal.md", "提案（Why / What Changes / Impact / 非功能需求）"),
]

# 工程宪法单独成篇。它在仓库根，不在 change 目录下，用 "root:" 前缀显式声明基准目录。
CONSTITUTION_PARTS = [("root:CONSTITUTION.md", "工程宪法（项目级硬规则）")]

# ---------------------------------------------------------------------------
# 页面骨架：所有颜色显式写死，不依赖任何外部 CSS / 预设主题类。
# 浅色主题，文字与背景对比度均 >= 4.5:1。
# ---------------------------------------------------------------------------
PAGE_CSS = """
:root {
  --bg: #ffffff;
  --panel: #f7f8fa;
  --border: #dfe3e8;
  --text: #1f2329;
  --text-sub: #4a515b;
  --text-muted: #6b7280;
  --accent: #185fa5;
  --accent-bg: #e6f1fb;
  --req: #0f6e56;
  --req-bg: #e1f5ee;
  --scn: #854f0b;
  --scn-bg: #faeeda;
  --code-bg: #f2f4f7;
  --warn-bg: #fdf0e6;
  --warn-border: #d9730d;
}
* { box-sizing: border-box; }
html, body { margin: 0; padding: 0; }
body {
  background: #ffffff;
  color: #1f2329;
  font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Hiragino Sans GB",
               "Microsoft YaHei", "Noto Sans CJK SC", sans-serif;
  font-size: 15px;
  line-height: 1.75;
}
.layout { display: flex; align-items: flex-start; }
.sidebar {
  position: sticky; top: 0; flex: 0 0 286px; height: 100vh; overflow-y: auto;
  background: #f7f8fa; border-right: 1px solid #dfe3e8; padding: 20px 14px 40px;
}
.sidebar-title { font-size: 13px; font-weight: 700; color: #4a515b; letter-spacing: .04em;
  margin: 0 0 10px; padding: 0 6px; }
.toc { list-style: none; margin: 0; padding: 0; }
.toc li { margin: 0; }
.toc a {
  display: block; padding: 4px 8px; border-radius: 5px; text-decoration: none;
  color: #4a515b; font-size: 13px; line-height: 1.5;
}
.toc a:hover { background: #e6f1fb; color: #185fa5; }
.toc .lv3 a { padding-left: 22px; font-size: 12.5px; color: #6b7280; }
.toc .lv3 a:hover { color: #185fa5; }
.toc .lv4 a { padding-left: 36px; font-size: 12px; color: #6b7280; }
.main { flex: 1 1 auto; min-width: 0; padding: 32px 44px 80px; max-width: 1080px; }
.doc-title {
  font-size: 26px; font-weight: 700; color: #1f2329; margin: 0 0 6px; line-height: 1.35;
}
.doc-meta { font-size: 12.5px; color: #6b7280; margin: 0 0 18px; }
.notice {
  background: #fdf0e6; border: 1px solid #d9730d; border-left-width: 4px;
  border-radius: 6px; padding: 12px 16px; margin: 0 0 26px;
  font-size: 13px; color: #5c3a06; line-height: 1.7;
}
.notice strong { color: #8a4b06; }
.notice code { background: #ffffff; border: 1px solid #e8d5bf; }
.part { margin: 0 0 42px; }
.part-head {
  margin: 34px 0 16px; padding: 9px 14px; background: #e6f1fb;
  border-left: 4px solid #185fa5; border-radius: 4px;
}
.part-head .part-name { font-size: 14px; font-weight: 700; color: #0c447c; }
.part-head .part-src { font-size: 12px; color: #185fa5; font-family: ui-monospace, Menlo, Consolas, monospace; }
h1, h2, h3, h4, h5, h6 { color: #1f2329; line-height: 1.4; }
h1 { font-size: 22px; margin: 30px 0 14px; }
h2 {
  font-size: 19px; margin: 32px 0 14px; padding-bottom: 8px;
  border-bottom: 2px solid #dfe3e8;
}
h3 { font-size: 16px; margin: 24px 0 10px; }
h4 { font-size: 14.5px; margin: 18px 0 8px; }
h5, h6 { font-size: 14px; margin: 16px 0 8px; color: #4a515b; }
p { margin: 10px 0; }
ul, ol { margin: 10px 0; padding-left: 24px; }
li { margin: 5px 0; }
li > ul, li > ol { margin: 4px 0; }
blockquote {
  margin: 14px 0; padding: 10px 16px; background: #f7f8fa;
  border-left: 4px solid #b8c2cc; color: #4a515b; border-radius: 0 4px 4px 0;
}
blockquote p { margin: 6px 0; }
code {
  background: #f2f4f7; border: 1px solid #e3e7ec; border-radius: 4px;
  padding: 1px 5px; font-size: 13px; color: #0c447c;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
pre {
  background: #f2f4f7; border: 1px solid #e3e7ec; border-radius: 6px;
  padding: 14px 16px; overflow-x: auto; margin: 14px 0;
}
pre code { background: transparent; border: none; padding: 0; color: #1f2329; font-size: 13px; }
table { border-collapse: collapse; width: 100%; margin: 16px 0; font-size: 13.5px; }
th, td { border: 1px solid #dfe3e8; padding: 8px 12px; text-align: left; vertical-align: top; }
th { background: #eef2f6; color: #1f2329; font-weight: 700; white-space: nowrap; }
tbody tr:nth-child(even) { background: #fafbfc; }
hr { border: none; border-top: 1px solid #dfe3e8; margin: 26px 0; }
.figure {
  margin: 18px 0; padding: 14px; background: #ffffff;
  border: 1px solid #dfe3e8; border-radius: 6px; overflow-x: auto;
}
a { color: #185fa5; }
strong { color: #1f2329; }
/* 任务复选框 */
li.task { list-style: none; margin-left: -20px; padding-left: 4px; }
li.task .box {
  display: inline-block; width: 13px; height: 13px; border: 1.5px solid #8a94a0;
  border-radius: 3px; margin-right: 7px; vertical-align: -1px; background: #ffffff;
}
li.task.done .box { background: #0f6e56; border-color: #0f6e56; }
li.task.done .txt { color: #6b7280; text-decoration: line-through; }
/* OpenSpec 语义增强：Requirement 卡 / Scenario 块 / GIVEN-WHEN-THEN 着色 */
h3.req {
  background: #e1f5ee; border-left: 4px solid #0f6e56; color: #085041;
  padding: 8px 12px; border-radius: 0 4px 4px 0; margin: 26px 0 10px;
}
h4.scn {
  background: #faeeda; border-left: 4px solid #854f0b; color: #633c06;
  padding: 6px 12px; border-radius: 0 4px 4px 0; margin: 16px 0 8px; font-size: 14px;
}
li.gwt { list-style: none; margin-left: -18px; padding-left: 6px; font-size: 13.5px; }
li.gwt .kw {
  display: inline-block; min-width: 58px; font-weight: 700; font-size: 12px;
  letter-spacing: .03em; margin-right: 6px;
}
li.gwt-g .kw { color: #185fa5; }
li.gwt-w .kw { color: #854f0b; }
li.gwt-t .kw { color: #0f6e56; }
li.gwt-a .kw { color: #6b21a8; }
.footer { margin-top: 54px; padding-top: 16px; border-top: 1px solid #dfe3e8;
  font-size: 12px; color: #6b7280; }
@media print {
  .sidebar { display: none; }
  .main { padding: 0; max-width: none; }
  body { font-size: 12px; }
}
"""

# GIVEN/WHEN/THEN/AND 关键字 → CSS 类别
GWT_KEYWORDS = {
    "GIVEN": "gwt-g",
    "WHEN": "gwt-w",
    "THEN": "gwt-t",
    "AND": "gwt-a",
}


# ---------------------------------------------------------------------------
# 行内渲染
# ---------------------------------------------------------------------------
def render_inline(text):
    """把一行 Markdown 文本渲染为 HTML（先转义，再处理行内标记）。"""
    # 1) 先整体转义，保证 < > & 不会破坏 HTML 结构
    out = html.escape(text, quote=False)

    # 2) 保护行内 code，避免其内部的 * _ 被当成强调标记
    code_spans = []

    def _stash_code(match):
        code_spans.append(match.group(1))
        return "\x00%d\x00" % (len(code_spans) - 1)

    out = re.sub(r"`([^`]+)`", _stash_code, out)

    # 3) 链接
    out = re.sub(r"\[([^\]]+)\]\(([^)\s]+)\)", r'<a href="\2">\1</a>', out)

    # 4) 强调：**bold** 优先于 *italic*
    out = re.sub(r"\*\*([^*]+)\*\*", r"<strong>\1</strong>", out)
    out = re.sub(r"(?<!\*)\*([^*\n]+)\*(?!\*)", r"<em>\1</em>", out)

    # 5) 还原 code
    def _restore_code(match):
        return "<code>%s</code>" % code_spans[int(match.group(1))]

    out = re.sub(r"\x00(\d+)\x00", _restore_code, out)
    return out


# ---------------------------------------------------------------------------
# 块级渲染
# ---------------------------------------------------------------------------
HEADING_RE = re.compile(r"^(#{1,6})\s+(.*)$")
HR_RE = re.compile(r"^\s*(?:---+|\*\*\*+|___+)\s*$")
LIST_RE = re.compile(r"^(\s*)(?:([-*+])|(\d+)\.)\s+(.*)$")
TASK_RE = re.compile(r"^\[([ xX])\]\s+(.*)$")
TABLE_SEP_RE = re.compile(r"^\s*\|[\s:\-\|]+\|\s*$")
FENCE_RE = re.compile(r"^\s*```\s*([A-Za-z0-9_\-]*)\s*$")


class Renderer(object):
    """把一份 Markdown 渲染成 HTML 片段，同时收集目录。"""

    def __init__(self, anchor_prefix):
        self.toc = []          # [(level, text, anchor)]
        self.prefix = anchor_prefix
        self.counter = 0

    def _anchor(self):
        self.counter += 1
        return "%s-a%d" % (self.prefix, self.counter)

    # -- 标题 ---------------------------------------------------------------
    def _heading(self, level, text):
        anchor = self._anchor()
        # 语义增强：OpenSpec 的 Requirement / Scenario 标题加样式类
        cls = ""
        if level == 3 and text.startswith("Requirement:"):
            cls = ' class="req"'
        elif level == 4 and text.startswith("Scenario:"):
            cls = ' class="scn"'
        # 目录只收 2~4 级；1 级作为文档主标题不入目录
        if 2 <= level <= 4:
            self.toc.append((level, text, anchor))
        return '<h%d id="%s"%s>%s</h%d>\n' % (
            level, anchor, cls, render_inline(text), level
        )

    # -- 列表 ---------------------------------------------------------------
    def _list_item_html(self, raw_text):
        """渲染单个列表项内容，识别任务复选框与 GIVEN/WHEN/THEN 关键字。"""
        classes = []
        body = raw_text
        prefix = ""

        task = TASK_RE.match(body)
        if task:
            done = task.group(1).lower() == "x"
            classes.append("task")
            if done:
                classes.append("done")
            prefix = '<span class="box"></span>'
            body = task.group(2)

        kw_match = re.match(r"^\*\*(GIVEN|WHEN|THEN|AND)\*\*\s*(.*)$", body)
        if kw_match:
            kw = kw_match.group(1)
            classes.append("gwt")
            classes.append(GWT_KEYWORDS[kw])
            prefix += '<span class="kw">%s</span>' % kw
            body = kw_match.group(2)

        inner = render_inline(body)
        if classes:
            return '<li class="%s">%s<span class="txt">%s</span></li>' % (
                " ".join(classes), prefix, inner
            )
        return "<li>%s</li>" % inner

    def _parse_list(self, lines, i):
        """从 lines[i] 开始解析一个列表（支持缩进续行与一级嵌套），返回 (html, next_index)。"""
        items = []  # (indent, ordered, raw_text)
        n = len(lines)
        while i < n:
            line = lines[i]
            if not line.strip():
                break
            m = LIST_RE.match(line)
            if m:
                indent = len(m.group(1))
                ordered = m.group(3) is not None
                text = m.group(4)
                # 续行：后续缩进且不是新列表项、不是空行 → 拼到当前项
                j = i + 1
                while j < n:
                    nxt = lines[j]
                    if not nxt.strip():
                        break
                    if LIST_RE.match(nxt):
                        break
                    if len(nxt) - len(nxt.lstrip()) >= 2:
                        text += " " + nxt.strip()
                        j += 1
                    else:
                        break
                items.append((indent, ordered, text))
                i = j
            else:
                break

        if not items:
            return "", i

        base = min(it[0] for it in items)
        html_parts = []
        stack = []  # [(indent, tag, 已输出 li 数)]

        for indent, ordered, text in items:
            tag = "ol" if ordered else "ul"
            if not stack or indent > stack[-1][0]:
                if stack:
                    # 嵌套列表挂在上一项内部
                    html_parts.append("<%s>" % tag)
                    stack.append([indent, tag, 0])
                else:
                    html_parts.append("<%s>" % tag)
                    stack.append([indent, tag, 0])
            while len(stack) > 1 and indent < stack[-1][0]:
                html_parts.append("</%s>" % stack[-1][1])
                stack.pop()
            if indent < stack[-1][0]:
                # 回退到已有层级
                while len(stack) > 1 and indent < stack[-1][0]:
                    html_parts.append("</%s>" % stack[-1][1])
                    stack.pop()
            html_parts.append(self._list_item_html(text))
            stack[-1][2] += 1

        while stack:
            html_parts.append("</%s>" % stack[-1][1])
            stack.pop()
        return "".join(html_parts) + "\n", i

    # -- 表格 ---------------------------------------------------------------
    def _parse_table(self, lines, i):
        n = len(lines)
        header_cells = self._split_row(lines[i])
        i += 1
        if i < n and TABLE_SEP_RE.match(lines[i]):
            i += 1
        rows = []
        while i < n and lines[i].strip().startswith("|"):
            rows.append(self._split_row(lines[i]))
            i += 1

        parts = ["<table>\n<thead>\n<tr>"]
        for cell in header_cells:
            parts.append("<th>%s</th>" % render_inline(cell))
        parts.append("</tr>\n</thead>\n<tbody>\n")
        for row in rows:
            parts.append("<tr>")
            for idx in range(len(header_cells)):
                cell = row[idx] if idx < len(row) else ""
                parts.append("<td>%s</td>" % render_inline(cell))
            parts.append("</tr>\n")
        parts.append("</tbody>\n</table>\n")
        return "".join(parts), i

    @staticmethod
    def _split_row(line):
        stripped = line.strip()
        if stripped.startswith("|"):
            stripped = stripped[1:]
        if stripped.endswith("|"):
            stripped = stripped[:-1]
        return [c.strip() for c in stripped.split("|")]

    # -- 主循环 -------------------------------------------------------------
    def render(self, md_text):
        lines = md_text.replace("\r\n", "\n").split("\n")
        out = []
        i = 0
        n = len(lines)

        while i < n:
            line = lines[i]

            if not line.strip():
                i += 1
                continue

            # 围栏代码块
            fence = FENCE_RE.match(line)
            if fence:
                lang = fence.group(1)
                i += 1
                buf = []
                while i < n and not FENCE_RE.match(lines[i]):
                    buf.append(lines[i])
                    i += 1
                i += 1  # 跳过结束围栏
                if lang.lower() == "svg":
                    # SVG 是作者维护的矢量图，属事实源的一部分，原样内联输出。
                    # 图中所有 fill 均由作者显式写死，不依赖任何预设主题类。
                    out.append('<div class="figure">\n%s\n</div>\n' % "\n".join(buf))
                    continue
                code = html.escape("\n".join(buf), quote=False)
                cls = ' class="lang-%s"' % lang if lang else ""
                out.append("<pre><code%s>%s</code></pre>\n" % (cls, code))
                continue

            # 标题
            hm = HEADING_RE.match(line)
            if hm:
                out.append(self._heading(len(hm.group(1)), hm.group(2).strip()))
                i += 1
                continue

            # 水平线
            if HR_RE.match(line):
                out.append("<hr>\n")
                i += 1
                continue

            # 引用块
            if line.lstrip().startswith(">"):
                buf = []
                while i < n and lines[i].lstrip().startswith(">"):
                    buf.append(lines[i].lstrip()[1:].lstrip())
                    i += 1
                inner = "".join(
                    "<p>%s</p>\n" % render_inline(b) for b in buf if b.strip()
                )
                out.append("<blockquote>\n%s</blockquote>\n" % inner)
                continue

            # 表格
            if line.strip().startswith("|") and i + 1 < n and TABLE_SEP_RE.match(lines[i + 1]):
                table_html, i = self._parse_table(lines, i)
                out.append(table_html)
                continue

            # 列表
            if LIST_RE.match(line):
                list_html, i = self._parse_list(lines, i)
                out.append(list_html)
                continue

            # 段落：吃到空行或下一个块级元素为止
            buf = []
            while i < n:
                cur = lines[i]
                if not cur.strip():
                    break
                if (
                    HEADING_RE.match(cur)
                    or HR_RE.match(cur)
                    or FENCE_RE.match(cur)
                    or LIST_RE.match(cur)
                    or cur.lstrip().startswith(">")
                    or (cur.strip().startswith("|") and i + 1 < n and TABLE_SEP_RE.match(lines[i + 1]))
                ):
                    break
                buf.append(cur.strip())
                i += 1
            if buf:
                out.append("<p>%s</p>\n" % render_inline(" ".join(buf)))

        return "".join(out)


# ---------------------------------------------------------------------------
# 页面组装
# ---------------------------------------------------------------------------
def resolve_part(rel_path):
    """把 parts 里的相对路径解析成绝对路径。

    默认相对 change 目录（openspec/changes/r1-core-agent-loop/）；
    以 "root:" 开头的相对仓库根（用于 CONSTITUTION.md 这类不在 change 内的工件）；
    以 "r3:" 开头的相对 r3-multi-agent-orchestration change 目录（R3 工件专用前缀，
    避免把两份变更混在同一基准目录下）。
    """
    if rel_path.startswith("root:"):
        return os.path.join(REPO_ROOT, rel_path[len("root:"):]), rel_path[len("root:"):]
    if rel_path.startswith("r3:"):
        # R3 已归档（openspec archive）：change 目录移入 changes/archive/<date>-<name>/。
        # 优先解析归档路径；若未来 R1 也归档，按同规则加 r1: 前缀即可。
        base = os.path.join(REPO_ROOT, "openspec", "changes",
                           "archive", "2026-12-07-r3-multi-agent-orchestration")
        return os.path.join(base, rel_path[len("r3:"):]), rel_path[len("r3:"):]
    return os.path.join(CHANGE_DIR, rel_path), rel_path


def _source_paths(parts):
    """以工件所在变更为事实源，跨目录组合稿另列设计来源。"""
    sources = {path.split("/")[2] for path, _ in parts
               if path.startswith("root:openspec/changes/")}
    if len(sources) == 1 and all(path.startswith("root:openspec/changes/") for path, _ in parts):
        return "openspec/changes/%s/" % html.escape(sources.pop())
    if "intent-routing-v2" in sources:
        return "openspec/changes/intent-routing-v2/ + openspec/designs/"
    return "openspec/changes/r1-core-agent-loop/"


def build_page(page_title, subtitle, parts, generated_at):
    """parts: [(相对路径, 段落说明)]，返回完整 HTML 字符串。"""
    sections = []
    toc_entries = []

    for idx, (rel_path, part_desc) in enumerate(parts, start=1):
        abs_path, display_src = resolve_part(rel_path)
        if not os.path.exists(abs_path):
            raise SystemExit("缺少源文件，无法渲染：%s" % abs_path)
        with open(abs_path, "r", encoding="utf-8") as fh:
            md_text = fh.read()

        renderer = Renderer("p%d" % idx)
        body = renderer.render(md_text)

        # 单篇分享稿沿用 Markdown 解析与同步校验，投屏样式和互动演示只用于该稿。
        if rel_path == "short-term-memory-sharing.md":
            template = os.path.join(REPO_ROOT, "tools", "memory-sharing.html.in")
            with open(template, encoding="utf-8") as fh:
                layout = fh.read()
            nav = "".join('<a href="#%s">%s</a>' % (anchor, html.escape(label))
                          for level, label, anchor in renderer.toc if level == 2)
            return (layout.replace("{{title}}", html.escape(page_title))
                    .replace("{{nav}}", nav).replace("{{body}}", body))

        sections.append(
            '<section class="part" id="part%d">\n'
            '<div class="part-head">'
            '<div class="part-name">%s</div>'
            '<div class="part-src">%s</div>'
            "</div>\n%s</section>\n"
            % (idx, html.escape(part_desc), html.escape(display_src), body)
        )
        toc_entries.append((idx, part_desc, display_src, renderer.toc))

    # 目录：先列各段落（指向段落锚点），再列段内 2~4 级标题
    toc_html = ['<div class="sidebar-title">目录</div>\n<ul class="toc">']
    for part_idx, part_desc, display_src, entries in toc_entries:
        toc_html.append(
            '<li><a href="#part%d">%s</a></li>' % (part_idx, html.escape(part_desc))
        )
        for level, text, anchor in entries:
            toc_html.append(
                '<li class="lv%d"><a href="#%s">%s</a></li>'
                % (level, anchor, html.escape(text))
            )
    toc_html.append("</ul>")

    return """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>%(title)s</title>
<style>%(css)s</style>
</head>
<body>
<div class="layout">
<nav class="sidebar">
%(toc)s
</nav>
<main class="main">
<h1 class="doc-title">%(title)s</h1>
<p class="doc-meta">%(subtitle)s</p>
<div class="notice">
<strong>本文件由 <code>tools/render-docs.py</code> 从 OpenSpec 工件自动生成，请勿手工编辑。</strong><br>
唯一事实源是 <code>openspec/</code> 下的 Markdown；需要改内容请改 Markdown 后重新执行
<code>python3 tools/render-docs.py</code>。手工改 HTML 会产生第二份事实源，造成规格漂移。
</div>
%(body)s
<div class="footer">
生成时间：%(generated_at)s ｜ 事实源：<code>%(source)s</code> ｜
渲染器：<code>tools/render-docs.py</code>（零第三方依赖）
</div>
</main>
</div>
</body>
</html>
""" % {
        "title": html.escape(page_title),
        "subtitle": html.escape(subtitle),
        "css": PAGE_CSS,
        "toc": "\n".join(toc_html),
        "body": "".join(sections),
        "generated_at": generated_at,
        "source": _source_paths(parts),
    }


# ---------------------------------------------------------------------------
# 入口
# ---------------------------------------------------------------------------
def main():
    parser = argparse.ArgumentParser(description="OpenSpec 工件 → HTML 渲染器")
    parser.add_argument("--check", action="store_true",
                        help="只校验 docs/ 下 HTML 是否已与 Markdown 同步，不写文件")
    args = parser.parse_args()
    trace_root = "root:openspec/changes/r4-turn-tracing-diagnostics/"
    version_root = "root:openspec/changes/r4-agent-runtime-versioning/"

    now = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")

    targets = [
        ("R3-意图识别与任务路由V2技术方案.html", "意图识别与任务路由 V2",
         "主 Agent 首次决策 · 工具校验 · 紧邻轮次快照",
         [("root:openspec/changes/intent-routing-v2/design.md", "当前实现与部署"),
          ("root:openspec/changes/intent-routing-v2/tasks.md", "验证记录与待验收项"),
          ("root:openspec/designs/intent-routing-v2.md", "目标架构与评审依据"),
          ("root:openspec/changes/intent-routing-v2/specs/intent-routing/spec.md", "验收场景"),
          ("root:openspec/changes/intent-routing-v2/specs/agent-orchestration/spec.md", "主 Agent 批次契约")]),
        ("短期记忆实现-团队分享.html", "短期记忆是怎么实现的？ · ai-cs-platform", "",
         [("short-term-memory-sharing.md", "短期记忆源码走读")]),
        ("R1-导读.html",
         "R1 导读（第一章 · 商用级 Agent 最小闭环）",
         "一页纸总览 · 能力地图 · 用户旅程 · 设计取舍 · 阅读路径",
         OVERVIEW_PARTS),
        ("R1-需求文档.html",
         "R1 需求文档（第一章 · 商用级 Agent 最小闭环）",
         "提案 + %d 份增量规格及验收场景" % len(SPEC_ORDER),
         REQUIREMENT_PARTS),
        ("R1-技术实现方案.html",
         "R1 技术实现方案（第一章 · 商用级 Agent 最小闭环）",
         "技术设计 + 可执行任务清单",
         DESIGN_PARTS),
        ("R1-上下文与记忆方案.html",
         "R1 §4 上下文与记忆技术方案",
         "决策 D1~D4 · M1~M4 分阶段实施 · 多实例 E2E 矩阵",
         CONTEXT_MEMORY_PARTS),
        ("R1-压缩收益守卫方案.html",
         "R1 §4.2 压缩收益守卫技术方案",
         "对 D1 的修正 · SDK 接入点 · 三道守卫 · 多实例熔断 · E2E 矩阵",
         COMPACTION_GUARD_PARTS),
        ("R1-M2长期记忆方案.html",
         "R1 M2 长期记忆技术方案",
         "MySQL 事实源 · ES 语义向量召回 · 写入补偿 · 查看界面 · 待拍板项",
         M2_MEMORY_PARTS),
        ("R1-M3会话蒸馏方案.html",
         "R1 M3 会话蒸馏与摘要技术方案",
         "空闲超时触发 · 小模型结构化蒸馏 · PII 双保险 · 幂等 · 多实例单执行 · 待拍板项",
         M3_DISTILLATION_PARTS),
        ("R1-M4全量回归报告.html",
         "R1 M4 全量回归自测报告",
         "4.6 五项判据真实证据 · 双实例同一会话上下文一致 · 压缩守卫回归 · 注释规范落地 · 实现代码清单",
         M4_REGRESSION_PARTS),
        ("R1-输入守卫方案.html",
         "R1 §5 输入守卫技术方案",
         "三级判定 · 小模型语义复核只收紧不放松 · 结构隔离 · 输出侧打码 · 多实例语义 · 决策点 D-G-1~6",
         INPUT_GUARD_PARTS),
        ("R1-守卫增强与内容安全方案.html",
         "R1 守卫增强 + 内容安全技术方案",
         "内容安全类目 · 注入覆盖增强（同义改写/编码/多轮/输出侧） · 红队语料回归评测 · 决策点 D-GM-1~4",
         GUARD_ENHANCEMENT_PARTS),
        ("R1-意图识别行业调研.html",
         "意图识别行业调研（主流商用 Agent 平台方案）",
         "Coze / Dify / Copilot Studio / Agentforce / Lex·Dialogflow 机制拆解 · 通用构件 · 路线对比 · 本工程映射",
         INTENT_RESEARCH_PARTS),
        ("R3-意图路由与多智能体方案.html",
         "R3 意图路由与多智能体编排（实现中 · E2E 已验证）",
         "确定性路由 + 领域 Agent 白名单 + 混合并行编排 · 槽位 6 项机制 · 失败降级矩阵 · 多实例语义 · E2E 测试报告",
         R3_MULTI_AGENT_REQUIREMENT_PARTS + R3_MULTI_AGENT_DESIGN_PARTS),
        ("R4-Agent运行版本与追溯建设方案.html", "Agent 运行版本与追溯建设方案",
         "实施中 · 单轮版本快照、调用证据、双轮差异与评测兼容",
         [(version_root + "proposal.md", "建设目标与边界"),
          (version_root + "design.md", "技术设计"),
          (version_root + "specs/agent-runtime-versioning/spec.md", "验收场景"),
          (version_root + "tasks.md", "实施与验收清单")]),
        ("R4-全链路追踪与诊断面板需求文档.html", "全链路追踪与诊断面板 · 需求文档",
         "ai-cs-platform 内置模块 · 用户路径、范围与验收场景",
         [(trace_root + "proposal.md", "交付范围"),
          (trace_root + "overview.md", "用户路径与排查实例"),
          (trace_root + "specs/turn-tracing/spec.md", "单轮追踪"),
          (trace_root + "specs/diagnostic-evidence/spec.md", "调用与引用证据"),
          (trace_root + "specs/diagnostic-query/spec.md", "授权查询"),
          (trace_root + "specs/diagnostic-panel/spec.md", "诊断面板")]),
        ("R4-全链路追踪与诊断面板技术实现方案.html", "全链路追踪与诊断面板 · 技术实现方案",
         "同一应用内采集、封存、交付和查询 · 多实例验证与发布门槛",
         [(trace_root + "design.md", "技术设计"),
          (trace_root + "tasks.md", "实施与验收任务")]),
        ("工程宪法.html",
         "工程宪法（CONSTITUTION）",
         "项目级硬规则：商用标准 / 多实例 / 注释 / 阿里 Java 规范",
         CONSTITUTION_PARTS),
    ]

    if not args.check:
        os.makedirs(DOCS_DIR, exist_ok=True)

    stale = []
    for filename, title, subtitle, parts in targets:
        page = build_page(title, subtitle, parts, now)
        out_path = os.path.join(DOCS_DIR, filename)
        if args.check:
            if not os.path.exists(out_path):
                stale.append("%s（不存在）" % filename)
                continue
            with open(out_path, "r", encoding="utf-8") as fh:
                old = fh.read()
            # 生成时间戳不参与比对，避免每次都判为过期
            if _strip_timestamp(old) != _strip_timestamp(page):
                stale.append(filename)
        else:
            # 未改变内容的工件保留原生成时间，避免修改其他章节。
            if os.path.exists(out_path):
                with open(out_path, "r", encoding="utf-8") as fh:
                    if _strip_timestamp(fh.read()) == _strip_timestamp(page):
                        continue
            with open(out_path, "w", encoding="utf-8") as fh:
                fh.write(page)
            print("已生成 docs/%s  (%d 字符)" % (filename, len(page)))

    if args.check:
        if stale:
            print("以下 HTML 与 Markdown 不同步，请执行 python3 tools/render-docs.py：")
            for item in stale:
                print("  - %s" % item)
            return 1
        print("docs/ 下 HTML 均与 Markdown 同步。")
    return 0


def _strip_timestamp(page):
    """去掉「生成时间：...」那一行，用于 --check 的内容比对。"""
    return re.sub(r"生成时间：[^｜]*｜", "生成时间：<ts> ｜", page)


if __name__ == "__main__":
    sys.exit(main())
