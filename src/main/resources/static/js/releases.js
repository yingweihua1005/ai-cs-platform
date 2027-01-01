/*
 * 版本更新记录的唯一数据源（tasks 10.8）。
 *
 * 侧栏版本号与 changelog.html 都从本数组读取，新增版本只需在数组首位插入一条，
 * 两处同时更新，无需改任何页面结构或样式。
 *
 * 字段约定：
 *   version 版本号（字符串，直接展示）
 *   date    发布日期（YYYY-MM-DD）
 *   changes 更新内容数组（每条一项）
 */
window.AICS_RELEASES = [
  {
    version: 'R5',
    date: '2027-01-01',
    changes: [
      '普通客服与评测共用 7070，分别执行问答和评测任务',
      '诊断面板支持查看当前租户各用户的脱敏会话与执行链路',
      '控制台按内容更新缓存，侧栏和更新记录显示同一构建标识'
    ]
  },
  {
    version: 'R4',
    date: '2026-12-31',
    changes: ['新增会话历史、新建会话和刷新续读', '支持单轮诊断、调用链耗时和会话蒸馏追踪']
  },
  {
    version: 'R3',
    date: '2026-12-31',
    changes: ['主智能体按需直调工具或委派领域智能体执行任务']
  },
  {
    version: 'R2',
    date: '2026-12-31',
    changes: ['接入知识库检索，按查询结果组织回答与引用']
  },
  {
    version: 'R1',
    date: '2026-12-08',
    changes: [
      '智能体最小闭环：意图路由、多轮对话、流式应答',
      '短期压缩收益守卫与长期记忆、会话蒸馏',
      '网页控制台：侧栏版本入口与更新记录页',
      '企业微信渠道接入与主备接管'
    ]
  }
];

// 直接预览源文件时不把未替换的模板标记冒充真实构建号。
const buildId = '@console.revision@';
window.AICS_CURRENT_VERSION = 'v' + window.AICS_RELEASES[0].version
  + (/^[0-9a-f]{8,12}$/.test(buildId) ? ' · ' + buildId : ' · 本地开发');
