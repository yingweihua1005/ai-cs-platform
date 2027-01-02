/* 版本中心和运行诊断共用。只解释已授权的历史内容，不读取当前配置，不执行模板和匹配表达式。 */
// 两处入口使用相同的展示名称，原始标识仍可用于定位和查询。
(() => {
  'use strict';
  const titles={'prompt.common':'公共提示词','prompt.decision':'决策提示词','prompt.summary':'汇总提示词',
    'prompt.instructions':'操作指令','prompt.capabilities':'可用能力','prompt.knowledge':'知识引用说明',
    'prompt.domain.constraint':'领域通用约束','prompt.review':'注入复核模板','prompt.content':'内容复核模板',
    'model.primary':'主模型','model.small':'小模型','build.jar':'运行制品','build.commit':'代码提交',
    'rag.strategy':'检索策略','routing.policy':'路由策略','memory.policy':'记忆策略',
    'memory.compaction':'上下文压缩','context.policy':'历史恢复','guard.input':'输入守卫','guard.output':'输出守卫',
    'guard.dictionary':'安全词库'};
  window.versionComponentName=k=>titles[k]||({'prompt.domain':'领域提示词','prompt.role':'角色配置','routing.domain':'领域契约'}[k.split('.').slice(0,2).join('.')]
    || (k.startsWith('tool.')?'MCP 工具':'组件'))+' · '+k.split('.').at(-1);
  const sources={CI:'构建流水线',ARTIFACT:'应用包',CONFIG:'平台配置',RULES:'安全规则',ENDPOINT:'模型服务',
    JAVA:'内置代码',DISCOVERY:'自动发现',ROLE:'角色定义',CONTRACT:'领域配置',MCP:'工具服务'};
  window.versionSourceName=value=>Object.hasOwn(sources,value)?sources[value]:value;
})();

window.renderVersionContent=function(body,data,id,against,node,source){
  'use strict';
  source=source||'版本';
  const {key,result,changes,left,right}=data;
  const baseline=source+' #'+against, selected=source+' #'+id;
  const guard=key==='guard.input'||key==='guard.output';
  // 只翻译平台字段。工具自行定义的参数及 JSON Schema 内部属性保留原名。
  const names={
    enabled:'启用状态',blockText:'拦截时用户看到的提示',maxInputChars:'开头检查范围',judgeTailChars:'末尾检查范围',
    reviewContextTurns:'复核参考的对话',rules:'检查规则',action:'命中后处理',description:'说明',id:'规则编号',
    pattern:'匹配表达式',externalModeration:'外部审核',provider:'审核服务',category:'分类',word:'词条',fuzzy:'模糊匹配',
    focusTurns:'连续追问时记住对象的轮数',focusSeconds:'记住追问对象的时长',pendingSeconds:'等待用户补充信息的时长',
    maxAnswerChars:'暂存回答长度上限',suspendReads:'挂起详情读取',maxSubtasks:'每轮首批动作上限',
    maxDelegations:'每轮可委派的助手数',branchTimeoutSeconds:'单个助手的处理时限',branchMaxIters:'单个助手的推理次数上限',
    modelId:'模型名称',maxCompletionTokens:'最大输出量',reasoningEffort:'推理强度',maxRetries:'最多重试',timeoutMs:'请求超时',
    kb:'知识库',topK:'最多召回',budget:'证据总长度上限',maxAttempts:'最多尝试',maxPerMinute:'每分钟请求上限',maxConcurrent:'并发上限',
    scope:'记忆范围',minScore:'最低匹配分数',summaryInjectionEnabled:'引入历史摘要',summaryInjectionLimit:'历史摘要上限',
    summaryInjectionDedupTtlSeconds:'摘要去重时长',embeddingModel:'向量模型',embeddingDims:'向量维度',
    embeddingLocal:'本地向量化',embeddingTimeoutMs:'向量化超时',esIndex:'检索索引',sessionMemoryTtlMs:'会话记忆保留时长',
    triggerTokens:'触发压缩的用量',triggerMessages:'触发压缩的消息数',keepTokens:'压缩后保留的原文量',
    minShrinkRatio:'最低压缩比例',maxConsecutiveFailures:'连续失败上限',failureTtlHours:'失败记录保留时长',
    context:'历史对话',maxInputTokens:'最大输入量',recoveryTurnLimit:'最多恢复的对话',recoveryMaxTokens:'恢复用量上限',
    agentStateIdleTtlHours:'空闲状态保留时长',ttlScanIntervalSeconds:'过期检查间隔',code:'领域代码',
    agentId:'助手标识',label:'名称',idPattern:'编号匹配表达式',reads:'可读取的信息',delegate:'委派配置',
    client:'服务',name:'名称',title:'标题',parameters:'调用参数',inputSchema:'输入格式',outputSchema:'输出格式',
    annotations:'附加说明',endpointDigest:'服务地址指纹',embeddingEndpointDigest:'向量服务地址指纹',esEndpointDigest:'检索服务地址指纹'
  };
  const units={
    maxInputChars:'字符',judgeTailChars:'字符',reviewContextTurns:'轮',focusTurns:'轮',focusSeconds:'秒',pendingSeconds:'秒',
    maxAnswerChars:'字符',branchTimeoutSeconds:'秒',branchMaxIters:'次',maxRetries:'次',timeoutMs:'毫秒',topK:'条',budget:'字符',
    maxAttempts:'次',summaryInjectionDedupTtlSeconds:'秒',embeddingTimeoutMs:'毫秒',sessionMemoryTtlMs:'毫秒',
    triggerMessages:'条',maxConsecutiveFailures:'次',failureTtlHours:'小时',recoveryTurnLimit:'轮',
    agentStateIdleTtlHours:'小时',ttlScanIntervalSeconds:'秒',maxCompletionTokens:'Token',maxInputTokens:'Token',
    triggerTokens:'Token',keepTokens:'Token',recoveryMaxTokens:'Token'
  };
  const actions={BLOCK:'直接拦截',SUSPICIOUS:'需要复核'};
  const lookup=(map,k)=>Object.hasOwn(map,k)?map[k]:k;
  const fingerprint=k=>['endpointDigest','embeddingEndpointDigest','esEndpointDigest'].includes(k);
  const label=k=>lookup(names,k);
  const object=v=>v!==null && typeof v==='object';
  const group=(cls,...children)=>{
    const el=node('div',cls);el.append(...children);return el;
  };
  const fold=(title,cls,...children)=>{
    const el=node('details',cls);
    el.append(node('summary','',title),...children);
    return el;
  };
  // 数字不经四舍五入再展示。旧引擎若无法无损读取长整数，改为展示原文。
  function parse(raw){
    return JSON.parse(raw,(k,v,context)=>{
      if(typeof v==='number'&&!Number.isSafeInteger(v)){
        if(context?.source)return context.source;
        if(Number.isInteger(v)||!Number.isFinite(v))throw new RangeError();
      }
      return v;
    });
  }
  function display(k,v){
    if(v===null)return '空值（null）';
    if(typeof v==='boolean')return k==='enabled'?(v?'已启用':'未启用'):(v?'是':'否');
    if(['timeoutMs','embeddingTimeoutMs','sessionMemoryTtlMs'].includes(k)&&typeof v==='number'&&v%1000===0)return v/1000+' 秒';
    if(typeof v==='number'&&Object.hasOwn(units,k))return v+' '+units[k];
    if(k==='action'&&typeof v==='string')return lookup(actions,v);
    if(k==='reasoningEffort')return lookup({none:'不启用',low:'低',medium:'中',high:'高'},v);
    if(k==='scope')return lookup({USER:'用户',SESSION:'当前会话'},v);
    return v===''?'空字符串':String(v);
  }
  // 复杂对象逐层展开，避免一次性创建整棵工具定义或词库的 DOM。
  function fields(value,translate=true){
    const list=node('dl','vc-fields');
    const entries=Object.entries(value);
    if(translate&&!Array.isArray(value)){
      // 使用者先看名称、开关和用途，技术标识与服务指纹留到最后。
      const rank=k=>['modelId','enabled','label','title','description'].includes(k)?0:
        fingerprint(k)||k==='idPattern'?2:1;
      entries.sort(([a],[b])=>rank(a)-rank(b));
    }
    if(!entries.length)return node('p','vc-note',Array.isArray(value)?'空列表':'空对象');
    for(const [k,v] of entries){
      const title=Array.isArray(value)?'第 '+(Number(k)+1)+' 项':translate?label(k):k;
      const cell=node('dd');
      if(translate&&fingerprint(k)&&typeof v==='string'){
        cell.append(fold('查看指纹','vc-more',node('code','',v)));
      }else if(object(v)){
        const hint=key==='guard.dictionary'&&Array.isArray(value)&&typeof v.word==='string'?v.word+' · '+display('action',v.action):
          translate&&typeof v.enabled==='boolean'?display('enabled',v.enabled):'查看 '+Object.keys(v).length+' 项';
        const more=fold(hint,'vc-more');
        more.ontoggle=()=>{
          if(more.open&&more.childElementCount===1)more.append(fields(v,translate&&!key.startsWith('tool.')));
        };
        cell.append(more);
        if(translate&&k==='context')more.open=true;
      }else cell.textContent=display(translate?k:'',v);
      list.append(node('dt','',title),cell);
    }
    return list;
  }
  // 保留规则的原始序号和顺序。筛选只作用于这一份历史配置。
  function ruleList(rules){
    const section=node('section','vc-rules');
    const filters=group('vc-filters');
    const rows=rules.map((rule,i)=>{
      const {description,action,id,pattern,...extra}=rule;
      const row=fold('','vc-rule',fields({id,pattern,...extra}));
      const tone=action==='BLOCK'?'block':action==='SUSPICIOUS'?'review':'';
      row.firstChild.append(node('span','vc-index',i+1),node('span','',description||id||'未命名规则'),
        node('span','vc-tag '+tone,display('action',action??'未记录')));
      return row;
    });
    for(const action of [null,...new Set(rules.map(r=>r.action))]){
      const count=action===null?rules.length:rules.filter(r=>r.action===action).length;
      const button=node('button','',(action===null?'全部':display('action',action))+' '+count);
      button.type='button';
      button.setAttribute('aria-pressed',String(action===null));
      button.onclick=()=>{
        for(const item of filters.children)item.setAttribute('aria-pressed',String(item===button));
        rows.forEach((row,i)=>{row.hidden=action!==null&&rules[i].action!==action;});
      };
      filters.append(button);
    }
    section.append(group('vc-row',node('h3','','检查规则'),filters));
    if(rows.length){
      section.append(node('p','vc-note','展开规则可查看匹配表达式和编号。'));
      for(const row of rows)section.append(row);
    }
    else section.append(node('p','vc-note','没有配置检查规则。'));
    return section;
  }
  function safety(config){
    const {enabled,blockText,maxInputChars,judgeTailChars,reviewContextTurns,rules,...extra}=config;
    const section=node('section','vc-guard');
    section.append(group('vc-status',node('span','vc-tag '+(enabled?'on':''),display('enabled',enabled)),
      node('b','',key==='guard.input'?'检查用户发来的消息':'检查助手发出的回复')));
    if(blockText!==undefined)section.append(group('vc-message',node('span','',label('blockText')),node('p','',display('',blockText))));
    const metrics=group('vc-metrics');
    for(const [k,v] of Object.entries({maxInputChars,judgeTailChars,reviewContextTurns})){
      if(v!==undefined)metrics.append(group('',node('span','',label(k)),node('b','',display(k,v))));
    }
    if(metrics.childElementCount)section.append(metrics);
    if(maxInputChars!=null)section.append(node('p','vc-note','长消息还会检查开头与后文的交界处。检查范围不限制用户发送的字数。'));
    if(Object.keys(extra).length)section.append(fields(extra));
    if(Array.isArray(rules)&&rules.every(r=>object(r)&&typeof r.action==='string'))section.append(ruleList(rules));
    else if(rules!==undefined)section.append(fields({rules}));
    return section;
  }
  function readable(part){
    if(part.format!=='JSON')return node('pre','vc-text',part.content);
    let config;
    try{config=parse(part.content);}
    catch{return node('p','vc-note','这份配置无法无损解析，请展开原始数据查看。');}
    if(!object(config))return node('pre','vc-text',display('',config));
    if(guard&&typeof config.enabled==='boolean')return safety(config);
    return fields(config);
  }
  function full(title,part){
    const raw=fold('原始数据','vc-raw',node('p','vc-note',part.format+' · 内容摘要 '+part.digest),node('pre','',part.content));
    return group('vc-full',group('vc-meta',node('b','',title),raw),readable(part));
  }
  // 服务端 null 是缺项，字符串 "null" 是配置中的显式空值。技术详情保留精确字面量。
  function change(d){
    const path=d.path.split('/').slice(1).map(k=>k.replaceAll('~1','/').replaceAll('~0','~'));
    const known=!key.startsWith('tool.')||path.length===1;
    const name=path.map(k=>!known?k:/^\d+$/.test(k)?'第 '+(Number(k)+1)+' 项':label(k)).join(' › ')||'整个组件';
    function value(raw){
      if(raw==null)return node('b','','没有此项');
      try{
        const v=parse(raw);
        if(object(v))return fields(v,known&&!key.startsWith('tool.'));
        return node('b','',display(known?path.at(-1):'',v));
      }catch{return node('b','',raw);}
    }
    const pair=(title,raw,cls)=>group(cls,node('span','',title),value(raw));
    return group('vc-change',node('h3','',name),
      group('vc-pair',pair(baseline,d.before,'vc-minus'),pair(selected,d.after,'vc-plus')),
      fold('字段路径与原始值','vc-more',node('code','',d.path||'根节点'),
        node('pre','',baseline+'  '+(d.before??'没有此项')+'\n'+selected+'  '+(d.after??'没有此项'))));
  }
  function patch(){
    const box=group('vc-patch');
    for(const d of changes){
      if(d.path!=null){box.append(change(d));continue;}
      for(const [raw,num,old] of [[d.before,d.oldLine,true],[d.after,d.newLine,false]]){
        if(raw==null)continue;
        const line=(old?'− '+baseline:'+ '+selected)+' · 第 '+num+' 行';
        box.append(node('pre',old?'vc-minus':'vc-plus',line+'  '+raw.replace(/\r/g,'␍').replace(/\n$/,'↵')));
      }
    }
    return box;
  }
  const view=node('section','vc');
  const results={UNKNOWN:against?'缺少可比内容，无法确认变化':'未记录可查看的内容',SAME:'内容相同',
    CHANGED:changes.length&&changes.every(d=>d.path!=null)?changes.length+' 项配置变化':'内容有变化',
    ADDED:'新增组件',REMOVED:'已移除组件',DRIFT:'同一轮出现多份内容，请分别查看'};
  if(against)view.append(group('vc-row',node('b','',baseline+' → '+selected),node('span','vc-note',results[result]||'无法比较')));
  else if(result!=='AVAILABLE')view.append(node('p','vc-note',results[result]||'无法查看'));
  if(changes.length)view.append(patch());
  for(const [title,parts] of [[baseline,left],[selected,right]]){
    parts.forEach((part,i)=>{
      const caption=title+(parts.length>1?' · 第 '+(i+1)+' 份':'');
      if((!against&&parts.length===1)||result==='ADDED'||result==='REMOVED')view.append(full(caption,part));
      else{
        const detail=fold(caption+' 的完整内容','vc-side');
        detail.ontoggle=()=>{if(detail.open&&detail.childElementCount===1)detail.append(full(caption,part));};
        view.append(detail);
      }
    });
  }
  body.append(view);
};
