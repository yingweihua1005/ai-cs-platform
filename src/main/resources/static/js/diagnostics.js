/* 会话与轮次只在当前页面保留。所有数据库文本均通过 textContent 呈现。 */
(() => {
  'use strict';
  const $ = selector => document.querySelector(selector);
  const token = localStorage.getItem('aics_token');
  const status = {APPLIED:'已应用',RETURNED:'已返回',LOADED:'已加载',CANCELLED:'已取消',OK:'成功',SUCCEEDED:'成功',FAILED:'失败',INTERRUPTED:'中断',INCOMPLETE:'未完成',
    RUNNING:'执行中',PENDING:'排队中',PUBLISHED:'已发布',WRITTEN:'已写出',DISCONNECTED:'连接断开',
    PARTIAL_ANSWER:'部分答复',PARTIAL_FAILURE:'部分任务失败',TIMEOUT:'请求超时',LOCAL_QUOTA:'超出本地检索限额',BATCH_LIMIT:'超出单批动作上限',UNVERIFIED:'工具结果未核实',CLARIFY:'需要澄清',NORMAL:'正常答复',FALLBACK:'兜底答复',BLOCKED:'已拦截',LEGACY:'历史明细不完整',RECOVERED:'仅恢复了终态',PARTIAL:'部分缺失',EXPIRED:'明细已过期',
    WRITE_FAILED:'写入失败，待人工核对',MISSING:'暂无明细',DISABLED:'未启用采集',SAVED:'已保存',UNKNOWN:'未知',COMPLETE:'完整',
    ANSWER_FROM_EVIDENCE:'返回可用依据',ESCALATE:'依据不足',BLOCKED_BY_POLICY:'策略阻止',
    PASS:'检查通过',BLOCK:'已拦截',SANITIZE:'已净化',CONFIRMED:'已确认',MATCHED:'已定位',AMBIGUOUS:'多处同号',RETRY:'待重试'};
  const labels = {branchId:'执行分支',verdict:'复核结论',stage:'调用阶段',total:'总 Token',requestTraceId:'请求追踪号',model:'模型',limit:'预算上限',restored:'恢复消息',removed:'裁剪消息',candidates:'候选数',input:'输入 Token',output:'输出 Token',cached:'缓存 Token',messages:'消息数',
    historyTurns:'历史轮数',memoryCount:'召回记忆',intent:'意图',count:'动作数',query:'查询摘要',hits:'命中规则',
    availableTools:'可用工具',choiceSeq:'关联选择',selectedBy:'模型步骤',callId:'调用标识',confidence:'置信度',blockCount:'返回块数',
    truncated:'截断',droppedBlocks:'丢弃块数',decision:'判定',action:'处理',latencyMs:'耗时',tool:'工具',
    elapsed_ms:'耗时',state:'状态',attempts:'尝试次数',outcome:'结果',reason:'原因',answerType:'答复类型'};
  const describe = value => Object.hasOwn(status,value) ? status[value] : value || '—';
  const tone = value => value === 'FAILED' ? 'err' : ['OK','SUCCEEDED'].includes(value) ? 'ok' : 'warn';
  const ms = n => n == null ? '—' : n.toLocaleString('zh-CN')+' ms';
  let selection, generation=0, request, page=1, sessions=[], currentRounds=[], roundPage=1;
  const node = (tag,cls,text) => {
    const el=document.createElement(tag);
    if (cls) el.className=cls;
    if (text != null) el.textContent=text;
    return el;
  };
  const button=(text,fn,cls='link')=>{
    const el=node('button',cls,text); el.type='button'; el.onclick=fn; return el;
  };
  function drawer(open) {
    $('#side').classList.toggle('shown',open);
    $('#choose').setAttribute('aria-expanded',String(open));
    $('#choose').textContent=open?'收起对话列表　⌃':'选择对话　⌄';
  }
  $('#choose').onclick=()=>drawer(!$('#side').classList.contains('shown'));
  document.addEventListener('keydown',e=>{
    if(e.key==='Escape'){drawer(false);$('#choose').focus();}
  });
  function clear() {
    versionJump=null;
    $('#tree').hidden=true;
    for (const part of ['#top','.nodes','#alert','.ticks']) $(part).replaceChildren();
  }
  function denied(message) {
    versions.close();
    generation++;
    request?.abort();
    clear();
    sessions=[];currentRounds=[];selection=null;
    $('nav').replaceChildren();$('#pages').replaceChildren();$('#search').reset();
    $('#top').textContent=message;
    drawer(false);
  }
  // 与后端短突发额度一致，快速切换时只保留最近一次用户选择。
  const starts=[];
  async function get(path,signal,retry=true) {
    const now=performance.now();
    while(starts.length && now-starts[0]>=2050)starts.shift();
    if(starts.length>=6){
      await new Promise(resolve=>setTimeout(resolve,2050-(now-starts[0])));
      signal.throwIfAborted();
      return get(path,signal,retry);
    }
    starts.push(now);
    if(!token || token!==localStorage.getItem('aics_token')) throw Error('401');
    const r=await fetch('/api/diagnostics/'+path,{headers:{Authorization:'Bearer '+token},cache:'no-store',signal});
    if(r.status===429 && retry && !signal.aborted){
      // 同一用户的其他页面或实例也会消耗全局额度，只补一次读取，不复用旧详情。
      if(!path.includes('/models/') && !path.includes('/version') && !path.includes('/component-content'))$('#top').textContent='查询较频繁，稍后自动重试…';
      await new Promise(resolve=>setTimeout(resolve,2100));
      signal.throwIfAborted();
      return get(path,signal,false);
    }
    if(!r.ok) throw Error(String(r.status));
    return (await r.json()).data;
  }

  // 版本详情直接按轮次查询，不读取已清理的 Trace 正文。
  const versions=$('#versions'), output=$('#versionData');
  let versionRequest, versionJump;
  const conclusions={SAME:'相同',CHANGED:'已变化',ADDED:'新增',REMOVED:'移除',USED:'已使用',
    NOT_USED:'未调用',PATH_CHANGED:'路径变化',DRIFT:'轮内漂移',UNKNOWN:'证据不足'};
  const stages={DECISION:'主模型决策',SUMMARY:'主模型汇总',DOMAIN:'领域推理',COMPACTION:'压缩',
    INPUT:'输入守卫',OUTPUT:'输出守卫',INPUT_WORDS:'输入词库',OUTPUT_WORDS:'输出词库',
    CONTENT:'内容复核',REVIEW:'风险复核',RAG:'知识检索',MCP:'工具调用',HISTORY:'历史恢复',MEMORY:'记忆召回',SDK:'模型传输',SMALL:'小模型'};
  const brief=value=>value==='UNPINNED'?'未提供修订号':value==='UNKNOWN'?'未知':value.slice(0,12);
  const versionLabel=side=>!side?'—':side.revision ? (/^[a-f0-9]{40,64}$/.test(side.revision)?brief(side.revision):side.revision)
    : side.digest?.slice(0,12) || side.observed.map(brief).join('、') || '未知';
  // 只在显式查看时取正文。控件不接收摘要或租户，关闭弹窗及切换查询会清空所有内容。
  function contentControl(row,id,against,signal){
    const box=node('section','rv-content'), body=node('section');
    const label=against?'查看内容差异':'查看组件内容';
    const open=button(label,async()=>{
      if(body.childNodes.length){
        body.replaceChildren();open.textContent=label;return;
      }
      open.disabled=true;body.textContent='正在核对历史版本…';
      const params=new URLSearchParams({key:row.key});
      if(against)params.set('against',against);
      try{
        const data=await get('turns/'+encodeURIComponent(id)+'/component-content?'+params,signal);
        if(signal.aborted || !box.isConnected || !versions.open)return;
        body.replaceChildren();
        window.renderVersionContent(body,data,id,against,node);
        open.textContent='收起正文';
      }catch(e){
        if(signal.aborted)return;
        body.textContent=e.message==='403'?'没有组件正文权限':'正文读取失败，请重新查询。';
        open.textContent='关闭提示';
      }finally{open.disabled=false;}
    });
    box.append(open,body);
    return box;
  }
  function versionRow(row,id,against,readable,signal){
    const compare=Boolean(against);
    const item=node('details'), title=node('summary');
    const text=compare ? versionLabel(row.left)+' → '+versionLabel(row.right) : versionLabel(row.right);
    title.append(node('b','',row.key),node('span','',text),node('span','',
      (compare?'装配 '+conclusions[row.configuration]+' · ':'')+(row.key.startsWith('build.')?'运行环境':conclusions[row.execution])));
    item.append(title);
    for(const [label,side] of [['对照',row.left],['排查',row.right]]){
      if(!side)continue;
      item.append(node('div','',label+' · '+side.source+' · '+side.count+' 次 · '+(side.digest || '无静态摘要')));
      if(side.revision)item.append(node('div','','修订标识  '+side.revision));
      if(side.observed.length)item.append(node('div','', '实际观察  '+side.observed.join('、')));
      if(side.firstCall)item.append(node('small','dim','首次调用 #'+side.firstCall));
    }
    if(readable && (row.left?.digest || row.right?.digest || row.key==='guard.dictionary')){
      item.append(contentControl(row,id,against,signal));
    }
    return item;
  }
  async function showVersions(id,against,p=1){
    versionRequest?.abort();
    const controller=versionRequest=new AbortController();
    output.textContent='正在读取版本…';
    try{
      const path=against?'version-diff?against='+encodeURIComponent(against)+'&':'versions?';
      const v=await get('turns/'+encodeURIComponent(id)+'/'+path+'page='+p,controller.signal);
      if(controller.signal.aborted)return;
      output.replaceChildren();
      for(const h of [v.against,v.current]){
        if(!h)continue;
        const coverage=h.coverage==='COMPLETE'?'采集完整':h.coverage==='PARTIAL'?'调用记录尚未封存或有缺失':
          h.manifestId?'版本格式不兼容':'未记录，原因未知';
        output.append(node('div','rv-id','轮次 #'+h.turnId+' · '+coverage+(h.manifestId?' · '+h.manifestId:'')));
      }
      const pages=Math.max(1,Math.ceil(Math.max(v.componentCount,v.callCount)/v.size));
      if(pages>1){
        const actions=node('div','tools');
        if(p>1)actions.append(button('上一页',()=>showVersions(id,against,p-1)));
        actions.append(node('span','',p+' / '+pages));
        if(p<pages)actions.append(button('下一页',()=>showVersions(id,against,p+1)));
        output.append(actions);
      }
      if(against)output.append(button('交换两轮，查看对照轮次的调用',()=>{
        $('#versionTurn').value=against;
        $('#versionAgainst').value=id;
        showVersions(against,id);
      }));
      if(v.calls.length)output.append(node('h3','','排查轮次的调用记录'));
      for(const call of v.calls){
        const line=node('details'), title=node('summary','', '#'+call.callSeq+' · '+(stages[call.stage]||call.stage)
          +' · '+call.branch+' · 第 '+call.attempt+' 次 · '+describe(call.outcome));
        line.append(title);
        for(const [k,value] of Object.entries(call.evidence))line.append(node('div','',k+'  '+value));
        if(versionJump && String(selection?.turnId)===id && versionJump.has(call.traceSeq)){
          line.append(button('定位节点 '+call.traceSeq,()=>{versions.close();versionJump.open(call.traceSeq);}));
        }
        output.append(line);
      }
      if(v.components.length)output.append(node('h3','',against?'组件差异 · 对照 → 排查':'组件版本'));
      if(!v.contentReadable)output.append(node('small','dim','当前账号可查看版本摘要，正文仅向获授权的账号开放。'));
      // 排查时优先展示本页中配置或执行有差异的组件，保持服务端分页边界。
      const changed=row=>['CHANGED','ADDED','REMOVED'].includes(row.configuration)
        || ['CHANGED','DRIFT','PATH_CHANGED'].includes(row.execution);
      if(against){
        const count=v.components.filter(changed).length;
        output.append(node('small','rv-count','本页 '+count+' 项变化，已排在前面。展开组件可查看详情。'));
        v.components.sort((a,b)=>Number(changed(b))-Number(changed(a)));
      }
      for(const row of v.components){
        const item=versionRow(row,id,against,v.contentReadable,controller.signal);
        if(against && changed(row))item.classList.add('rv-changed');
        output.append(item);
      }
      versions.scrollTop=0;
    }catch(error){
      if(controller.signal.aborted)return;
      output.textContent=error.message==='404'?'轮次不存在或不可查看':'版本查询失败，请检查登录状态后重试。';
    }
  }
  $('#versionQuery').onsubmit=e=>{
    e.preventDefault();showVersions($('#versionTurn').value,$('#versionAgainst').value);
  };
  $('#versionsOpen').onclick=()=>{
    $('#versionTurn').value=selection?.turnId||'';
    $('#versionAgainst').value='';
    versions.showModal();
    if(selection)$('#versionQuery').requestSubmit();
  };
  $('#versionsClose').onclick=()=>versions.close();
  versions.onclose=()=>{versionRequest?.abort();output.replaceChildren();};
  window.addEventListener('storage',e=>{if(e.key==='aics_token'||e.key===null)versions.close();});

  // 选择代次与取消共同防止旧响应覆盖后来选中的会话。
  async function load({id,session,refresh=false,round,push=false,restore,phase}={}) {
    const version=++generation;
    request?.abort();request=new AbortController();
    const signal=request.signal;
    if(push && selection)history.replaceState({...history.state,side:$('aside').scrollTop,top:$('.pane').scrollTop},'');
    clear();$('#top').textContent='正在读取链路…';
    try {
      if(refresh) {
        const query=new URLSearchParams({page,days:$('#period').value});
        const keyword=$('#keyword').value.trim();
        if(keyword) query.set(/^#\d+$/.test(keyword)?'turnId':'q',keyword.replace(/^#/,''));
        if($('#status').value) query.set('status',$('#status').value);
        const list=await get('sessions?'+query,signal);
        if(version!==generation)return;
        sessions=list;
        if(!id) {id=list[0]?.turnId;session=list[0]?.sessionId;}
      }
      if(!id){
        selection=null;currentRounds=[];history.replaceState(null,'',location.pathname);drawList();$('#top').textContent='没有匹配的对话，请更换条件。';return;
      }
      const view=await get('turns/'+encodeURIComponent(id),signal);
      if(version!==generation)return;
      session=view.sessionId;
      // 深链接和搜索可能命中第二页及以后的历史轮。显式翻页优先于锚点。
      round=round || Math.floor((view.newerRounds||0)/20)+1;
      const summary=sessions.find(s=>s.sessionId===session);
      if(!summary) sessions.unshift(view);
      const rounds=summary?.rounds===1 ? [view] : selection?.sessionId===session && roundPage===round && !refresh ? currentRounds : await get('sessions/'+session+'/turns?page='+round,signal);
      if(version!==generation)return;
      selection=view;currentRounds=rounds;roundPage=round;
      const fromUrl=new URLSearchParams(location.search);
      const background=phase==='distill' || (!push && fromUrl.get('turn')===String(id) && fromUrl.get('phase')==='distill');
      const state={id,round,page};
      const url='?turn='+encodeURIComponent(id)+(background?'&phase=distill':'');
      if(push) history.pushState(state,'',url);
      else history.replaceState(state,'',url);
      drawList();drawTree(view,background);
      if(restore?.side!=null)$('aside').scrollTop=restore.side;
      $('.pane').scrollTop=restore?.top||0;
      if(round===1 || push)drawer(false);
    } catch(e) {
      if(signal.aborted || version!==generation)return;
      if(['401','403'].includes(e.message)){
        denied(e.message==='401'?'登录已过期，请重新登录。':'当前通道不支持管理诊断。');return;
      }
      const reasons={'400':'请检查筛选条件，关键词至少两个字。','404':'未找到可查看的记录。','429':'操作过快，请稍后重试。'};
      $('#top').replaceChildren(node('p','hint',reasons[e.message]||'暂时无法读取诊断数据。'),
        button('重新加载',()=>load({id,refresh:true})));
      drawer(false);
    }
  }
  // 只汇总同一条父链上的连带错误。不同分支即使是同名工具也各自保留。
  function diagnose(rows){
    const byId=new Map(rows.map(r=>[r.seq,r])), derived=new Map(), attempts=new Map();
    const failed=rows.filter(r=>r.status==='FAILED')
      .sort((a,b)=>(a.startOffsetMs??Infinity)-(b.startOffsetMs??Infinity)||a.seq-b.seq);
    for(const r of failed){
      if(r.type==='HTTP' && byId.get(r.parentSeq)?.type==='RAG'){
        if(!attempts.has(r.parentSeq))attempts.set(r.parentSeq,[]);
        attempts.get(r.parentSeq).push(r);
      }
      let parent=byId.get(r.parentSeq);
      for(let depth=0;parent && depth<12;depth++){
        if(parent.status==='FAILED' && (parent.type==='TURN' ||
            parent.type==='RAG' && r.type==='HTTP' || parent.type==='TOOL' && r.type==='MCP' ||
            parent.type==='AGENT' && (parent.note===r.note || ['MODEL','VALIDATE','MCP','TOOL'].includes(r.type)))){
          derived.set(parent.seq,r.seq);
        }
        parent=byId.get(parent.parentSeq);
      }
    }
    const problems=[];
    for(const r of failed){
      if(derived.has(r.seq))continue;
      const retries=r.type==='HTTP'?attempts.get(r.parentSeq):null;
      if(retries && r!==retries[0])continue;
      const recovered=Boolean(retries && byId.get(r.parentSeq)?.status==='OK');
      const impact=recovered?'后续重试已取得检索结果。':retries?.length>1?
        '同次检索有 '+retries.length+' 次请求失败，可展开各次尝试核对。':r.impact;
      problems.push({r,recovered,impact});
    }
    // 有未解决的故障时优先定位，重试成功仍保留提示。
    problems.sort((a,b)=>Number(a.recovered)-Number(b.recovered));
    return {problems,derived};
  }

  function outcome(view,problems){
    if(view.status!=='SUCCEEDED')return [describe(view.status),tone(view.status)];
    const active=problems.filter(p=>!p.recovered);
    if(active.some(p=>p.r.type==='VALIDATE'))return ['调用被拦截','err'];
    if(view.detail?.answerType==='BLOCKED')return ['已拦截','warn'];
    if(active.length)return ['存在异常','warn'];
    if(problems.length)return ['重试恢复','warn'];
    return [view.detail?.completeness==='COMPLETE'?'成功':'已结束',view.detail?.completeness==='COMPLETE'?'ok':'neutral'];
  }

  function incident(problem,reveal){
    const {r,recovered,impact}=problem;
    const box=node('section','incident '+(recovered?'warn':'err'));
    const head=node('div','between');
    const title=node('div','incident-title');
    title.append(node('span','alarm',recovered?'↻':'!'),node('strong','',recovered?'重试已恢复':r.service||'服务未记录'),
      node('span','sep','/'),node('b','','#'+r.seq+' '+r.name));
    head.append(title,button('定位节点 ↓',()=>reveal(r.seq)));
    box.append(head,node('p','why',r.cause||'该步骤失败，未记录具体原因'));
    const context=[r.inputs?.['模型'],r.inputs?.['提议工具'],impact].filter(Boolean);
    if(context.length)box.append(node('p','effect',context.join('  ·  ')));
    return box;
  }

  async function copyFields(el,data){
    const value=JSON.stringify(data,null,2);
    try{
      await navigator.clipboard.writeText(value);
      el.textContent='已复制';
    }catch{
      // 浏览器禁用剪贴板时仍可手动复制同一份脱敏数据。
      const section=el.closest('.io-box');
      let pre=section.querySelector('pre');
      if(!pre){pre=node('pre','',value);pre.tabIndex=0;section.append(pre);}
      const range=document.createRange();range.selectNodeContents(pre);
      const selected=window.getSelection();selected.removeAllRanges();selected.addRange(range);
      el.textContent='已选中，请手动复制';
    }
    setTimeout(()=>{el.textContent='复制 JSON';},2000);
  }

  // 每次只向服务端索取用户展开的节点。折叠、换轮后不复用上次的原文。
  function modelPanel(view,r,box,background){
    let revision=0;
    function render(parent,title,data,output){
      const part=node('section','io-box '+(output?'wire-out':'wire-in'));
      const head=node('div','between io-title');
      const copy=button('复制 JSON',()=>copyFields(copy,data));
      copy.setAttribute('aria-label','复制'+title+' JSON');
      head.append(node('b','',title),copy);
      const pre=node('pre','',JSON.stringify(data,null,2));
      pre.tabIndex=0;
      part.append(head,pre);
      parent.append(part);
    }
    async function show(){
      const current=++revision, signal=request.signal;
      box.textContent='正在读取本次模型报文…';
      try{
        const path=background?'/distillation/models/':'/models/';
        const calls=await get('turns/'+view.turnId+path+r.seq,signal);
        if(signal.aborted || current!==revision || !box.isConnected)return;
        box.replaceChildren();
        if(!calls.length){
          box.textContent='该节点未采集原文或已超过 30 分钟。';
          return;
        }
        calls.forEach((call,index)=>{
          const title=node('div','wire-info');
          title.append(node('b','',calls.length>1?'第 '+(index+1)+' 次请求':'模型原文'),
            node('span','dim','未脱敏 · 仅临时保留 30 分钟'));
          box.append(title);
          if(call.problem){
            box.append(node('p','warn',call.problem==='LIMIT'?'报文超过采集上限':'报文解析不完整'));
            return;
          }
          const pair=node('div','io-pair');
          render(pair,'输入 messages · '+call.messages.length,call.messages,false);
          if(call.output?.message){
            render(pair,call.output.finish_reason?'模型返回':'模型返回 · 不完整',call.output,true);
          }else{
            pair.append(node('p','dim','未收到可展示的模型返回消息'));
          }
          box.append(pair);
        });
      }catch(e){
        if(signal.aborted || current!==revision || !box.isConnected)return;
        if(['401','403'].includes(e.message)){denied('请从内部控制台重新登录。');return;}
        box.replaceChildren(node('span','warn','模型报文暂时无法读取　'),button('重试',show));
      }
    }
    return (hide,bulk)=>{
      revision++;
      box.replaceChildren();
      if(hide)return;
      if(!view.modelDebug){box.textContent='此轮次未开放模型原文调试';return;}
      if(bulk)box.append(button('查看模型原文',show));
      else show();
    };
  }

  // 这是查询时的会话进度，不能填进已封存的轮次耗时。
  function followUp(view,rows){
    const block=node('section','follow-up');
    const saved=rows.filter(r=>r.type==='STATE_SAVE');
    const state={DISTILL_DONE:'已生成摘要',DISTILL_PENDING:'处理中',DISTILL_FAILED:'处理失败'};
    const current=state[view.distillationState]||(view.distillationIncluded===false?'不在处理范围':
      view.sessionState==='ACTIVE'?'会话尚未关闭':view.sessionState==='CLOSED'?'等待调度':'暂无任务记录');
    const written=view.writtenMemories==null?'':'，写入 '+view.writtenMemories+' 条记忆';
    const distill=view.distillationEnabled?current+written:'未启用'+(view.distillationState?'，历史记录'+current+written:'');
    const last=saved.at(-1);
    let memory=last?last.status==='OK'?'已写回 '+(last.attributes?.messages??'—')+' 条消息':describe(last.status):'无写回记录';
    if(saved.some(r=>r.status==='FAILED'))memory='有写回失败';
    for(const [title,value] of [['短期记忆',memory],['轮次诊断',describe(view.availability)],
        ['回答交付',describe(view.delivery)],['会话蒸馏 · 当前',distill]]){
      const item=node('div','');item.append(node('small','dim',title),node('b','',value));block.append(item);
    }
    block.append(node('small','dim','长期记忆当前'+(view.memoryEnabled?'已启用':'未启用')+'。会话关闭后才可能异步蒸馏，刷新可查看最新状态。'));
    return block;
  }

  function payloads(r){
    const pair=node('div','io-pair');
    for(const [key,title,cls] of [['inputs','输入','io-in'],['outputs','输出','io-out']]){
      const section=node('section','io-box '+cls);
      const head=node('div','between io-title');
      head.append(node('b','',title));
      section.append(head);
      const data=r[key]||{},items=Object.entries(data);
      if(items.length){
        const copy=button('复制 JSON',()=>copyFields(copy,data));
        copy.setAttribute('aria-label','复制'+r.name+title+' JSON');
        head.append(copy);
        const dl=node('dl','io-values');
        for(const [name,value] of items){
          const display=typeof value==='boolean'?(value?'是':'否'):
            typeof value==='number' && name.endsWith('分')?value.toFixed(4):
            ['状态','结论','判定','交付'].includes(name)?describe(String(value)):String(value);
          dl.append(node('dt','',name),node('dd',name==='错误码'?'mono':'',display));
        }
        section.append(dl);
      }else{
        section.append(node('p','dim',r.note==='未启用'?'未启用，无调用数据':'该节点未记录可展示的'+title+'值'));
      }
      pair.append(section);
    }
    return pair;
  }

  function drawList(){
    const nav=$('nav'),pos=$('aside').scrollTop;
    nav.replaceChildren();$('#pages').replaceChildren();
    sessions.forEach(s=>{
      const chosen=s.sessionId===selection?.sessionId;
      const item=button('',()=>load({id:s.turnId,push:true}),'rec');
      item.setAttribute('aria-pressed',String(chosen));
      const heading=node('span','between');
      heading.append(node('small','','会话 '+s.sessionId),node('small','',s.createdAt?.replace('T',' ').slice(5,16)));
      const line=node('span','meta');
      const [result,level]=s.turnId===selection?.turnId?outcome(selection,diagnose(selection.detail?.nodes||[]).problems)
        :s.status==='SUCCEEDED'?['已结束','neutral']:[describe(s.status),tone(s.status)];
      line.append(node('span','pill '+level,result),
        document.createTextNode((s.rounds?s.rounds+' 轮 · ':'')+'#'+s.turnId));
      item.append(heading,node('small','owner',s.ownerLabel),node('b','',s.question||'轮次 #'+s.turnId),node('span','excerpt',s.answer||describe(s.availability)),line);
      nav.append(item);
      if(!chosen || (currentRounds.length===1 && roundPage===1))return;
      currentRounds.forEach(r=>{
        const b=button('#'+r.turnId+'　'+(r.question||describe(r.status)),()=>load({id:r.turnId,push:true,round:roundPage}),'round');
        const selected=r.turnId===selection.turnId;
        b.setAttribute('aria-current',String(selected));
        if(selected){
          const [label,style]=outcome(selection,diagnose(selection.detail?.nodes||[]).problems);
          if(style==='err'||style==='warn')b.append(node('span','pill '+style,label));
        }
        nav.append(b);
      });
      if(roundPage>1)nav.append(button('较新轮次',()=>load({id:selection.turnId,round:roundPage-1}),'round'));
      if(currentRounds.length===20)nav.append(button('更早轮次',()=>load({id:selection.turnId,round:roundPage+1}),'round'));
    });
    if(page>1)$('#pages').append(button('上一页',()=>{page--;load({refresh:true});}));
    if(sessions.length>=20)$('#pages').append(button('下一页',()=>{page++;load({refresh:true});}));
    $('aside').scrollTop=pos;
  }
  function fields(parent,data){
    const kv=node('div','kv');
    for(const [key,value] of Object.entries(data||{})){
      if(value!=null && typeof value!=='object' && labels[key]){
        kv.append(node('span','',labels[key]),node('b','',key==='answerType'?describe(value):String(value)));
      }
    }
    if(kv.children.length)parent.append(kv);
  }
  function drawTree(view,background=false) {
    const data=view.detail||{}, top=$('#top'), panel=$('.nodes'), notice=$('#alert');
    top.replaceChildren();$('#tree').hidden=false;
    const heading=node('div','between turnhead','会话 '+view.sessionId+'　/　轮次 #'+view.turnId);
    heading.append(button('刷新',()=>load({id:view.turnId,refresh:true})));
    const q=node('div','q');q.append(node('small','owner',view.ownerLabel+' · 用户提问'),node('b','',view.question||'无可展示摘要'));
    const stats=node('div','stats');
    const rows=data.nodes||[],refs=data.references||[];
    const {problems,derived}=diagnose(rows);
    const [result,resultTone]=outcome(view,problems);
    const rag=data.durations?.RAG;
    const items=[['处理结果',result],['整轮用时',ms(view.totalMs)],['模型首段',ms(data.firstModelTextMs)],
      ['知识检索',data.knowledgeEnabled===false?'已关闭':rag?ms(rag.wallMs):data.completeness==='COMPLETE'?'未发起':'—'],
      ['Token 用量',view.calls && view.tokens!=null?view.tokens.toLocaleString('zh-CN'):'—']];
    items.forEach(([title,text],i)=>{
      const stat=node('div','stat');stat.append(node('small','',title),node('b',i?'':resultTone,text));stats.append(stat);
    });
    top.append(heading,q,stats);
    const facts=[];
    // 旧快照把部分汇总答复归入澄清，优先采用已留存的路由结论。
    const answerType=data.answerType==='CLARIFY' && data.routeV2?.reason==='PARTIAL_FAILURE'?'PARTIAL_ANSWER':data.answerType;
    if(answerType && result!=='调用被拦截')facts.push(describe(answerType));
    if(view.status==='SUCCEEDED' && problems.length)facts.push('回复流程已结束');
    if(data.routeV2?.intent && result!=='调用被拦截')facts.push('意图 '+data.routeV2.intent);
    if(view.firstWriteMs!=null)facts.push('服务端首次发布正文 '+ms(view.firstWriteMs));
    const attempts=rows.filter(r=>r.type==='MODEL');
    if(attempts.length){
      const known=attempts.filter(r=>r.attributes?.input!=null && r.attributes?.output!=null).length;
      facts.push('主 Agent 与子 Agent 用量覆盖 '+known+'/'+attempts.length+' 次');
    }
    if(facts.length)top.append(node('small','dim',facts.join('　·　')));
    const response=node('details','response');
    response.append(node('summary','','回答摘要 · '+refs.length+' 个引用　/　交付 '+describe(view.delivery)));
    const answer=node('p','',view.answer||'无可展示摘要');response.append(answer);
    top.append(response,followUp(view,rows));
    // 计量和请求是两个事实来源，重试或异常期间可能不一致，不能用某个数字掩盖差异。
    const usages=attempts.filter(r=>r.attributes?.input!=null && r.attributes?.output!=null).length;
    if(view.calls!=null && usages>view.calls){
      top.append(node('div','hint','用量记录不一致 · '+usages+' 个模型节点返回用量，轮次账本仅记录 '+view.calls+' 次。请核对计量日志。'));
    }
    if(view.sessionState==='CLOSED'){
      const tabs=node('div','phase-tabs');
      const choose=next=>{
        const url='?turn='+encodeURIComponent(view.turnId)+(next?'&phase=distill':'');
        history.replaceState(history.state,'',url);
        clear();
        drawTree(view,next);
        $('.phase-tabs [aria-pressed=true]').focus({preventScroll:true});
      };
      for(const [title,active] of [['对话处理',false],['关闭后蒸馏',true]]){
        const tab=button(title,()=>choose(active),'phase-tab');
        tab.setAttribute('aria-pressed',String(background===active));
        tabs.append(tab);
      }
      if(view.distillationState==='DISTILL_FAILED')tabs.lastChild.classList.add('err');
      top.append(tabs);
    }else background=false;
    $('.section-title').textContent=background?'会话蒸馏瀑布树':'调用链瀑布树';
    $('.legend').hidden=background;
    if(background){
      const job=view.distillation||{};
      const info=['会话 #'+view.sessionId];
      if(view.closedAt)info.push('关闭于 '+String(view.closedAt).replace('T',' '));
      if(job.startedAt)info.push('最近执行 '+job.startedAt.replace('T',' '));
      if(view.retryCount)info.push('历史失败 '+view.retryCount+' 次');
      if(view.summaryId)info.push('摘要 #'+view.summaryId);
      if(job.totalMs!=null)info.push('后台用时 '+ms(job.totalMs)+'，不计入对话耗时');
      top.append(node('p','job-info',info.join('　·　')));
      if(!job.nodes?.length){
        const pending=view.distillationIncluded && view.distillationEnabled &&
          (!view.distillationState || view.distillationState==='DISTILL_PENDING');
        notice.append(node('p','hint',pending?'会话已关闭，等待后台任务完成。点击刷新查看进度。':'未采集本次蒸馏明细或记录已过期。'));
        $('#openAll').onclick=$('#closeAll').onclick=null;
        return;
      }
      drawTimeline(view,job,job.nodes,[],answer,job.totalMs,true);
      return;
    }
    if(!rows.length){
      notice.append(node('div','hint',describe(view.availability)+'。无法还原调用时间轴。'));
      fields(panel,data.guard);
      for(const [title,review] of [['注入风险复核',data.guard?.review],['内容安全复核',data.guard?.content_review],
        ['输出复核',data.guard?.output_recheck],['模型调用',data.usage?.calls]]){
        if(!review || !Object.keys(review).length)continue;
        panel.append(node('h3','',title));
        for(const item of Array.isArray(review)?review:[review])fields(panel,item);
      }
      [...(data.tools||[]),...(data.knowledge||[])].forEach(entry=>fields(panel,entry));
      return;
    }
    drawTimeline(view,data,rows,refs,answer,view.totalMs,false);
  }

  // 两棵树分别按本次执行时钟绘制，所有定位及模型查询都在对应树内完成。
  function drawTimeline(view,data,rows,refs,answer,duration,background){
    const panel=$('.nodes'),notice=$('#alert'),response=answer.parentElement;
    const {problems,derived}=diagnose(rows);
    if(duration)for(let i=0;i<=4;i++)$('.ticks').append(node('span','',Math.round(i*duration/4)+(i?'ms':'')));
    const children=new Map(),controls=new Map(),folded=new Set();
    for(const row of rows){
      const parent=row.parentSeq||0;
      if(!children.has(parent))children.set(parent,[]);
      children.get(parent).push(row);
    }
    function visit(parent,depth){
      if(depth>12)return;
      const list=children.get(parent)||[];
      list.sort((a,b)=>a.startOffsetMs-b.startOffsetMs||a.seq-b.seq);
      for(const r of list){
        if(controls.has(r.seq))continue;
        const wrapper=node('div','node'+(depth?' child':''));
        wrapper.style.setProperty('--depth',Math.min(depth,3));
        const disabled=r.note==='未启用';
        const chained=derived.get(r.seq);
        const level=disabled?'neutral':tone(r.status),extra=node('div','expand');
        const line=button('',()=>toggle(!extra.hidden),'line '+level);
        const wire=['MODEL','SMALL_MODEL'].includes(r.type)?node('div','wire'):null;
        const update=wire?modelPanel(view,r,wire,background):null;
        const toggle=(hide,bulk=false)=>{
          extra.hidden=hide;line.setAttribute('aria-expanded',String(!hide));
          update?.(hide,bulk);
        };
        controls.set(r.seq,{line,toggle,extra,wrapper,parent});
        if(children.has(r.seq)){
          const fold=button('−',()=>{
            if(folded.has(r.seq))folded.delete(r.seq);else folded.add(r.seq);
            syncBranches();
          },'fold');
          fold.setAttribute('aria-label',r.name+'的子节点');
          fold.setAttribute('aria-expanded','true');
          wrapper.classList.add('group');
          wrapper.append(fold);
          controls.get(r.seq).fold=fold;
        }
        extra.id='detail-'+r.seq;line.setAttribute('aria-controls',extra.id);toggle(true);
        const mark=node('span','mark');
        const tag=node('span','type '+r.type,r.type.replace(/^(MEMORY|SUMMARY|DISTILL)_.+$/,'$1'));
        tag.title=r.type;
        mark.append(tag,node('b','',r.name));
        const bar=node('span','track');
        if(duration && r.startOffsetMs!=null && r.elapsedMs!=null){
          const range=node('i');range.style.left=100*r.startOffsetMs/duration+'%';
          range.style.width=100*r.elapsedMs/duration+'%';bar.append(range);
        }
        const note=chained?'受节点 #'+chained+' 影响':r.cause||
          (r.note===r.status?'业务执行已结束':describe(r.note||r.reasonCode));
        const badge=disabled?'未启用':chained?'受影响':r.type==='CHOICE' && r.status==='OK'?'已提议':
          r.type==='TURN' && r.status==='SUCCEEDED'?'已结束':describe(r.status);
        line.append(mark,bar,node('span','time',ms(r.elapsedMs)),node('span','pill '+level,badge),
          node('span','caret','›'),node('span','desc '+level,note));
        const meta=node('div','meta node-meta');
        meta.append(node('b','',r.service||'服务未记录'),node('span','','节点 #'+r.seq),
          node('span','','分支 '+(r.branchId||'未记录')));
        if(r.startOffsetMs!=null)meta.append(node('span','','开始于 +'+ms(r.startOffsetMs)));
        if(r.type==='MEMORY_INJECT' && r.attributes?.sourceSession && r.attributes.sourceTurn){
          meta.append(button('来源会话 #'+(r.attributes.sourceSession||'—')+' · 查看蒸馏 →',()=>{
            load({id:String(r.attributes.sourceTurn),push:true,phase:'distill'});
          }));
        }
        if(chained)meta.append(button('定位原因 #'+chained,()=>reveal(chained)));
        extra.append(meta);
        if(wire)extra.append(wire,node('b','dim','调用摘要'));
        extra.append(payloads(r));
        if(r.type==='TURN')fields(extra,{requestTraceId:data.requestTraceId,answerType:data.answerType});
        const origin=r.attributes?.choiceSeq||r.attributes?.selectedBy;
        if(origin)extra.append(button('定位上游节点 '+origin+' →',()=>reveal(origin)));
        for(const b of r.attributes?.blocks||[]){
          const block=node('div','block','['+b.citation+'] 文档 '+(b.documentId||'未知')+'　·　分块 '+(b.chunkId||'未知')+'　·　模型可见性 '+describe(b.modelVisible));
          block.id='e-'+r.seq+'-'+b.citation;block.tabIndex=-1;extra.append(block);
        }
        wrapper.append(line,extra);panel.append(wrapper);visit(r.seq,depth+1);
      }
    }
    visit(0,0);
    function syncBranches(){
      for(const [seq,c] of controls){
        const parent=controls.get(c.parent);
        c.wrapper.hidden=Boolean(parent?.wrapper.hidden || folded.has(c.parent));
        if(c.wrapper.hidden && c.extra.querySelector('.wire'))c.toggle(true);
        if(c.fold){
          c.fold.textContent=folded.has(seq)?'+':'−';
          c.fold.setAttribute('aria-expanded',String(!folded.has(seq)));
        }
      }
    }
    if(!background)versionJump={has:seq=>controls.has(seq),open:seq=>reveal(seq)};
    const reveal=seq=>{
      const c=controls.get(seq);
      if(!c)return;
      let ancestor=c.parent;
      while(ancestor && controls.has(ancestor)){folded.delete(ancestor);ancestor=controls.get(ancestor).parent;}
      syncBranches();c.toggle(false);c.line.focus({preventScroll:true});c.wrapper.scrollIntoView({block:'start'});
    };
    if(problems.length){
      controls.get(problems[0].r.seq)?.toggle(false);
      notice.append(incident(problems[0],reveal));
      if(problems.length>1){
        const rest=node('details','other-issues');
        rest.append(node('summary','','另有 '+(problems.length-1)+' 条异常记录'));
        problems.slice(1).forEach(p=>rest.append(incident(p,reveal)));
        notice.append(rest);
      }
    }
    if(data.completeness==='PARTIAL')notice.append(node('div','hint warn','明细经过裁剪，仅展示已保留的执行证据。'));
    const links=new Map();
    let returnTo;
    for(const ref of refs){
      const row=node('div','block','['+ref.citation+'] '+(ref.state==='MISSING'?'未找到对应证据':describe(ref.state))+'　');
      for(const candidate of ref.candidates){
        const link=button('查看文档 '+(candidate.block.documentId||'未知')+' → ',()=>{
          reveal(candidate.seq);
          const block=$('#e-'+candidate.seq+'-'+ref.citation);
          if(block){block.focus();block.scrollIntoView({block:'center'});}
          const original=returnTo || link;
          returnTo=null;
          panel.querySelector('.back')?.remove();
          const back=button('返回回答',()=>{original.focus();back.remove();},'link back');
          block?.append(back);
        });
        row.append(link);
        if(ref.state==='MATCHED')links.set(ref.citation,link);
      }
      response.append(row);
      if(ref.state!=='MATCHED'){
        response.open=true;notice.append(node('div','hint warn','引用 ['+ref.citation+'] 需复核，请核对当轮来源。'));
      }
    }
    // 只链接无歧义的编号，保留原句位置，无需将回答渲染为 HTML。
    if(links.size && view.answer){
      answer.replaceChildren();
      const marker=/\[(\d{1,5})\]/g;
      let start=0;
      for(const match of view.answer.matchAll(marker)){
        const destination=links.get(Number(match[1]));
        if(!destination)continue;
        const jump=button(match[0],()=>{returnTo=jump;destination.click();},'citation');
        jump.setAttribute('aria-label','查看引用 '+match[1]);
        answer.append(view.answer.slice(start,match.index),jump);
        start=match.index+match[0].length;
      }
      answer.append(view.answer.slice(start));
    }
    $('#openAll').onclick=()=>{folded.clear();syncBranches();controls.forEach(c=>c.toggle(false,true));};
    $('#closeAll').onclick=()=>controls.forEach(c=>c.toggle(true));
  }
  $('#search').onsubmit=e=>{e.preventDefault();page=1;drawer(false);load({refresh:true,push:true});};
  $('#reset').onclick=()=>{$('#search').reset();page=1;load({refresh:true});};
  window.addEventListener('popstate',e=>{
    const id=new URLSearchParams(location.search).get('turn');
    const refresh=page!==e.state?.page || !sessions.length;
    page=e.state?.page||1;
    load({id,round:e.state?.round||1,refresh,restore:e.state});
  });
  window.addEventListener('storage',e=>{if(!e.key||e.key==='aics_token')denied('身份已变更，请重新登录。');});
  document.addEventListener('visibilitychange',()=>{
    if(!document.hidden && selection)load({id:selection.turnId,refresh:true});
  });
  load({id:new URLSearchParams(location.search).get('turn'),refresh:true});
})();
