/* 页面只保存当前查询，浏览器前进后退根据地址重新鉴权读取。 */
(() => {
  'use strict';
  const $=q=>document.querySelector(q), view=$('#view'), dialog=$('dialog');
  const token=localStorage.getItem('aics_token'), revision=document.body.dataset.revision;
  const state={SAME:'相同',CHANGED:'已变化',ADDED:'新增',REMOVED:'移除',UNKNOWN:'证据不足',
    COMPLETE:'完整',PARTIAL:'未完整封存',SUCCEEDED:'成功',FAILED:'失败',RUNNING:'执行中',CANCELLED:'取消',INTERRUPTED:'中断'};
  const titles={'prompt.common':'公共提示词','prompt.decision':'决策提示词','prompt.summary':'汇总提示词',
    'prompt.instructions':'操作指令','prompt.capabilities':'可用能力','prompt.knowledge':'知识引用说明',
    'prompt.domain.constraint':'领域通用约束','prompt.review':'注入复核模板','prompt.content':'内容复核模板',
    'model.primary':'主模型','model.small':'小模型','build.jar':'运行制品','build.commit':'代码提交',
    'rag.strategy':'检索策略','routing.policy':'路由策略','memory.policy':'记忆策略',
    'memory.compaction':'上下文压缩','context.policy':'历史恢复','guard.input':'输入守卫','guard.output':'输出守卫'};
  const label=k=>titles[k]||({'prompt.domain':'领域提示词','prompt.role':'角色配置','routing.domain':'领域契约'}[k.split('.').slice(0,2).join('.')]
    || (k.startsWith('tool.')?'MCP 工具':'组件'))+' · '+k.split('.').at(-1);
  let request,detailRequest;
  function node(tag,cls,text){
    const el=document.createElement(tag);
    if(cls)el.className=cls;
    if(text!=null)el.textContent=text;
    return el;
  }
  function group(cls,...children){
    const el=node('div',cls);
    el.append(...children.filter(x=>x!=null));return el;
  }
  function action(name,call,cls='link'){
    const el=node('button',cls,name);el.type='button';el.onclick=call;return el;
  }
  function link(name,href,cls){
    const el=node('a',cls,name);el.href=href;return el;
  }
  function url(mode,args={}){
    const params=new URLSearchParams();
    for(const [k,v] of Object.entries(args))if(v)params.set(k,v);
    return '#'+mode+(params.size?'?'+params:'');
  }
  const digest=x=>{const el=node('code','',x?.slice(0,12)||'未知');if(x)el.title=x;return el;};
  const tag=x=>node('span','tag '+x,state[x]||'未知');
  const keyCell=k=>group('',node('span','',label(k)),node('small','mono',k));
  const time=x=>x?.slice(0,19)||'—';
  function errorMessage(e){
    return ({401:'登录已失效，请重新登录',403:'账号未获访问权限',404:'找不到可见的版本或组件',
      400:'请检查版本编号和组件标识',429:'查询频繁，请稍后再试'})[e.message]||'版本查询失败，请稍后重试';
  }
  async function get(path,params,signal,retry=true){
    if(!token||token!==localStorage.getItem('aics_token'))throw Error('401');
    const query=new URLSearchParams();
    for(const [k,v] of Object.entries(params))if(v)query.set(k,v);
    const r=await fetch('/api/diagnostics/versions'+path+(query.size?'?'+query:''),{
      signal,cache:'no-store',headers:{Authorization:'Bearer '+token}});
    if(r.status===429&&retry){
      await new Promise(resolve=>setTimeout(resolve,2100));signal.throwIfAborted();
      return get(path,params,signal,false);
    }
    if(!r.ok)throw Error(String(r.status));
    const result=await r.json();signal.throwIfAborted();
    if(token!==localStorage.getItem('aics_token'))throw Error('401');
    return result.data;
  }
  function content(id,key,against){
    detailRequest?.abort();
    const {signal}=detailRequest=new AbortController();
    $('#docTitle').textContent=label(key);
    const body=$('#document');body.textContent='正在校验组件内容…';
    dialog.showModal();dialog.scrollTop=0;
    get('/'+id+'/content',{key,against},signal).then(data=>{
      if(signal.aborted||!dialog.open)return;
      body.replaceChildren();window.renderVersionContent(body,data,id,against,node);
    }).catch(e=>{if(!signal.aborted)body.textContent=errorMessage(e);});
  }
  function empty(title,hint){
    return group('card empty',node('h2','',title),node('p','',hint));
  }
  function table(headings,rows){
    const table=node('table'),head=table.createTHead().insertRow(),body=table.createTBody();
    for(const h of headings)head.append(node('th','',h));
    for(const cols of rows){
      const tr=body.insertRow();
      cols.forEach((value,i)=>{
        const td=tr.insertCell();td.dataset.label=headings[i];
        td.append(value instanceof Node?value:node('span','',value??'—'));
      });
    }
    return group('table',table);
  }
  // 分页使用服务端返回的总量，组件引用与运行筛选参数保留在当前地址。
  function pager(data,mode,args){
    const pages=Math.max(1,Math.ceil(data.total/data.size));
    if(pages===1&&data.page===1)return;
    const go=n=>url(mode,{...args,page:n});
    view.append(group('pager',data.page>1?link('上一页',go(data.page-1),'btn'):null,
      node('span','',data.page+' / '+pages),data.page<pages?link('下一页',go(data.page+1),'btn'):null));
  }
  function form(fields,submit,fn){
    const el=node('form');
    const inputs=fields.map(([name,value,placeholder,numeric])=>{
      const wrap=node('label','',name), input=node('input');
      input.placeholder=placeholder;input.value=value||'';
      if(numeric){input.inputMode='numeric';input.pattern='[1-9][0-9]{0,18}';input.required=true;}
      wrap.append(input);el.append(wrap);return input;
    });
    el.append(node('button','primary',submit));
    el.onsubmit=e=>{e.preventDefault();const route=fn(...inputs.map(i=>i.value.trim()));
      if(route===location.hash)load();else location.hash=route;};
    return el;
  }
  function snapshots(data,args){
    const {base,key,hash}=args;
    if(key)view.append(group('notice stack',node('strong','',key),digest(hash),link('清除筛选','#versions')));
    if(base)view.append(group('notice intro',node('strong','','对照版本 #'+base+' · 请选择另一版本进行比较'),
      link('取消对照',url('versions',{key,hash}))));
    view.append(group('intro',node('h2','','已记录 '+data.total+' 个版本'),
      node('p','','统计已绑定版本的运行，按最近运行时间排序。')));
    if(!data.items.length)view.append(empty('暂无匹配的 Agent 版本','采集开启后，Agent 首次执行会自动登记版本。'));
    else view.append(table(['版本','组件数','运行次数','完整封存','首次运行','最近运行','操作'],data.items.map(r=>[
      group('',link('版本 #'+r.id,url('detail',{id:r.id})),node('small','mono',r.manifest.slice(0,12))),
      r.componentCount,link(r.runs+' 次',url('runs',{id:r.id,key})),r.complete+' / '+r.runs,
      time(r.firstRun),time(r.lastRun),group('actions',link('详情',url('detail',{id:r.id})),
        base===r.id?node('span','tag','对照'):base?link('与 #'+base+' 对比',url('compare',{id:r.id,base})):
        link('设为对照',url('versions',{...args,base:r.id}))) ])));
    pager(data,'versions',args);
  }
  function components(data,args){
    const search=form([['组件标识',args.key,'按完整标识查询，例如 prompt.role.ORDER']],'查询历史',key=>url('components',{key}));
    if(args.key)search.append(link('全部组件','#components'));
    view.append(search,group('intro',node('h2','','静态组件 · '+data.total+' 个修订'),node('p','','引用数按不同装配快照统计。')));
    if(!data.items.length)view.append(empty('暂无匹配的组件','可从 Agent 版本详情进入指定组件的历史。'));
    else view.append(table(['组件','内容摘要','登记时间','引用版本','操作'],data.items.map(r=>[
      keyCell(r.key),digest(r.digest),time(r.registered),
      link(r.snapshots+' 个版本',url('versions',{key:r.key,hash:r.digest})),
      group('actions',link('修订历史',url('components',{key:r.key})),
        link('查看修订',url('detail',{id:r.sampleId,focus:r.key}))) ])));
    pager(data,'components',args);
  }
  function compareForm(args){
    const el=form([['对照版本',args.base,'版本编号',true],['排查版本',args.id,'版本编号',true]],
      '对比版本',(base,id)=>url('compare',{base,id}));
    if(args.base&&args.id)el.append(link('交换两侧',url('compare',{id:args.base,base:args.id}),'btn'));
    view.append(el);
  }
  function renderDetail(data,mode,args){
    const {id,against,entries}=data;
    const base=against||null;
    const intro=group('card',group('intro',node('h2','',base?'版本 #'+base+' → 版本 #'+id:'版本 #'+id),
      group('actions',link('运行记录',url('runs',{id})),base?link('单独查看',url('detail',{id})):
        link('设为对照',url('versions',{base:id})))));
    if(data.evaluationReadable)intro.querySelector('.actions').append(base?
      link('对比评测',url('evaluations',{id:base,next:id})):link('配套评测',url('evaluations',{id})));
    if(base)intro.append(node('p','mono','对照   '+(data.baselineManifest||'未知')));
    intro.append(node('p','mono','清单   '+(data.manifest||'未知')+' · '+data.format));
    if(args.focus)intro.append(link('查看完整清单',url('detail',{id})));
    view.append(intro);
    const changed=r=>['ADDED','REMOVED','CHANGED'].includes(r.configuration);
    const count=entries.items.filter(changed).length;
    view.append(group('intro',node('h2','','组件清单 · '+entries.total),
      node('p','',base?'本页 '+count+' 项装配变化，实际调用见运行记录。':'查看内容摘要、引用历史及实际使用情况。')));
    if(!data.contentReadable)view.append(node('p','muted','当前账号仅可查看版本元数据。'));
    if(!entries.items.length)view.append(empty('暂无可显示的组件','请检查历史清单格式或页码。'));
    const side=s=>!s?node('span','muted','—'):group('',digest(s.digest),s.revision?node('small','mono',s.revision):null);
    const rows=entries.items.sort((a,b)=>Number(changed(b))-Number(changed(a))).map(r=>{
      const actions=group('actions');
      if(data.contentReadable&&(r.left?.digest||r.right?.digest))
        actions.append(action(base?'查看差异':'查看内容',()=>content(id,r.key,base)));
      actions.append(link('历史',url('components',{key:r.key})));
      if(r.right)actions.append(link('运行',url('runs',{id,key:r.key})));
      return [keyCell(r.key),...(base?[side(r.left),side(r.right),tag(r.configuration)]:[r.right.source,side(r.right)]),actions];
    });
    if(rows.length)view.append(table(base?['组件','对照版本','排查版本','装配差异','操作']:['组件','来源','版本摘要','操作'],rows));
    pager(entries,mode,args);
    if(args.focus){
      const target=[...view.querySelectorAll('td small')].find(el=>el.textContent===args.focus);
      if(target){target.closest('tr').style.background='#e6f1ff';target.scrollIntoView({block:'center'});}
    }
  }
  function runs(data,args){
    const {id,key,used}=args;
    view.append(group('intro',node('h2','','版本 #'+id+' · '+data.total+' 次运行'),link('返回版本详情',url('detail',{id}))));
    if(key)view.append(group('notice intro',node('strong','',key),link(used?'全部运行':'只看实际使用',
      url('runs',{id,key,used:used?null:'1'}))));
    const usage=r=>r.uses!=null?r.uses+' 次':r.coverage==='COMPLETE'?'未记录调用':'未知';
    if(!data.items.length)view.append(empty('暂无匹配的运行','可返回版本详情查看其他组件。'));
    else view.append(table(['轮次','运行时间','业务状态','版本记录',...(key?['使用次数']:[]),'操作'],data.items.map(r=>[
      '#'+r.turnId,time(r.started),tag(r.status),tag(r.coverage),...(key?[usage(r)]:[]),
      link('查看诊断','/diagnostics.html?turn='+r.turnId+'&v='+encodeURIComponent(revision)) ])));
    pager(data,'runs',args);
  }
  // 先选对照批次，再选排查批次。只保留版本号和批次号，切换页面时重新鉴权。
  function evaluations(data,args){
    const {id,base,next,baseline}=args, batches=data.batches;
    const compare=base||next;
    const back=compare?url('compare',{id:next||id,base:base||id}):url('detail',{id});
    const step=next?'选择对照批次':base?'选择排查批次':'配套评测';
    view.append(group('intro',node('h2','','版本 #'+id+' · '+step),link(compare?'返回组件对比':'返回版本详情',back)),
      group('notice',node('strong','','同一实例配套的离线评测'),
        node('p','','评测使用隔离会话、关闭记忆并限制工具。下表统计该版本关联的执行，签名材料需要在查看报告时核验。')));
    if(base)view.append(group('intro',node('p','mono','对照版本 #'+base+' · '+baseline),
      link('重选对照',url('evaluations',{id:base,next:id}))));
    if(!data.connected)view.append(node('p','muted','未配置工作台只读连接，当前仅展示执行记录。'));
    if(!batches.items.length)view.append(empty('暂无关联批次','只关联执行时已记录配套装配的评测，旧批次不按构建号推断。'));
    else view.append(table(['工作台批次','首次执行','已绑定','完整封存','未过期签名','操作'],batches.items.map(r=>{
      const ready=r.signed===r.bound&&r.complete===r.bound&&r.assemblies===1;
      const target=next?url('evaluations',{id:next,base:id,baseline:r.runId}):url('report',{id,run:r.runId,base,baseline});
      const label=next?'选为对照':base?'查看对比':'核验报告';
      return [node('span','mono',r.runId),time(r.started),r.bound,r.complete,r.signed,
        r.assemblies!==1?'包含多个评测装配':!ready?'证据不足':data.connected?link(label,target):'未连接'];
    })));
    pager(batches,'evaluations',args);
  }
  // 未知和错误独立呈现。整批无可评分样本时不能将空分母显示为零分。
  function report(data,args){
    const {id,base,baseline}=args;
    const actions=group('actions',link('返回批次',url('evaluations',{id,base,baseline})));
    if(base)actions.append(link('交换两侧',url('report',{id:base,run:baseline,base:id,baseline:args.run})),
      link('查看组件差异',url('compare',{id,base})));
    view.append(group('intro',node('h2','','配套评测 · 工作台首判'),actions));
    const caption={SINGLE:'批次已核验',DIFFERENT_CRITERIA:'用例或判分口径不同，不计算差值',
      INCOMPLETE:'存在未计分样本，不计算差值',COMPARABLE:'同口径通过率变化'};
    const delta=data.difference;
    view.append(group('notice',node('strong','',caption[data.comparison]+(delta==null?'':'  '+(delta>0?'+':'')+delta.toFixed(2)+' 个百分点')),
      node('p','','通过率 = 通过 /（通过 + 失败）。未知与错误单列。结果仅反映配套的隔离评测环境。')));
    function line(version,score){
      const n=score.passed+score.failed;
      return [link('版本 #'+version,url('detail',{id:version})),node('span','mono',score.runId),
        n?(100*score.passed/n).toFixed(2)+'%':'暂无判分',n,score.passed,score.failed,score.unknown,score.errors];
    }
    const rows=[line(id,data.current)];
    if(base)rows.unshift(line(base,data.baseline));
    view.append(table(['版本','工作台批次','通过率','计分数','通过','失败','未知','错误'],rows));
  }
  async function load(){
    request?.abort();dialog.close();view.replaceChildren();
    const {signal}=request=new AbortController();
    const [mode='versions',query]=location.hash.slice(1).split('?');
    const args=Object.fromEntries(new URLSearchParams(query));
    const {id,key,base,hash,page}=args;
    for(const tab of document.querySelectorAll('nav a'))tab.removeAttribute('aria-current');
    $(mode==='components'?'#componentsTab':mode==='compare'?'#compareTab':'#listTab').setAttribute('aria-current','page');
    window.scrollTo(0,0);
    try{
      for(const n of [id,base,page,args.next])if(n&&!/^[1-9]\d{0,18}$/.test(n))throw Error('400');
      if(mode==='compare')compareForm(args);
      if(mode==='compare'&&(!base||!id)){
        view.append(empty('选择两个 Agent 版本','从版本列表设为对照，或填写两个版本编号。'),link('从列表选择','#versions'));return;
      }
      view.setAttribute('aria-busy','true');
      if(['detail','compare','runs','evaluations','report'].includes(mode)&&!id)throw Error('400');
      const uuid=/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/;
      if(mode==='evaluations'||mode==='report'){
        if(Boolean(base)!==Boolean(args.baseline)||(args.baseline&&!uuid.test(args.baseline)))throw Error('400');
        const path='/'+id+'/evaluations';
        if(mode==='evaluations')evaluations(await get(path,{page},signal),args);
        else{
          if(!uuid.test(args.run))throw Error('400');
          view.append(node('p','muted','正在核验工作台批次与签名原件…'));
          const result=await get(path+'/'+args.run,{against:base,baseline:args.baseline},signal);
          view.replaceChildren();report(result,args);
        }
      }
      else if(mode==='components')components(await get('/components',{key,page},signal),args);
      else if(mode==='runs')runs(await get('/'+id+'/runs',{key,page,used:args.used?'true':''},signal),args);
      else if(mode==='detail'||mode==='compare')renderDetail(await get('/'+id,{page,against:base,key:args.focus,size:100},signal),mode,args);
      else snapshots(await get('',{page,key,digest:hash},signal),args);
    }catch(e){
      if(signal.aborted)return;
      const message=mode==='report'?({409:'批次未完成或证据不一致，暂不展示成绩',
        503:'工作台报告或核验服务暂不可用，请稍后重试'})[e.message]:null;
      view.replaceChildren();
      const error=empty(message||errorMessage(e),'');
      if(mode==='report'&&e.message!=='401')error.append(link('返回评测批次',url('evaluations',{id})));
      error.append(e.message==='401'?link('重新登录','/login'):link('查看版本列表','#versions'));
      view.append(error);
    }finally{if(!signal.aborted)view.removeAttribute('aria-busy');}
  }
  $('#reload').onclick=load;$('#close').onclick=()=>dialog.close();
  dialog.onclose=()=>{detailRequest?.abort();$('#document').replaceChildren();};
  window.addEventListener('hashchange',load);
  window.addEventListener('storage',e=>{if(e.key==='aics_token'||e.key===null)load();});
  window.addEventListener('pagehide',()=>{request?.abort();dialog.close();view.replaceChildren();});
  window.addEventListener('pageshow',e=>{if(e.persisted)load();});
  load();
})();
