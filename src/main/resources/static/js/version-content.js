/* 版本中心和诊断面板共用同一套差异渲染。仅接收已授权的内容，所有外部文本按字面展示。 */
window.renderVersionContent=function(body,data,id,against,node){
  'use strict';
  const results={AVAILABLE:'已登记正文',UNKNOWN:'正文缺失或版本不可比',SAME:'内容相同',
    CHANGED:'内容变化',ADDED:'新增组件',REMOVED:'移除组件',DRIFT:'本轮有多份内容，请分别查看'};
  const heading=node('strong','',results[data.result]||'无法比较');
  body.append(heading);
  if(data.changes.length){
    const patch=node('section','rv-patch');
    for(const d of data.changes){
      // 缺项与 JSON null 分开，保留换行及空白差异。禁止执行模板中的标记。
      if(d.path!=null)patch.append(node('code','rv-path',d.path||'根节点'));
      for(const [value,num,isOld] of [[d.before,d.oldLine,true],[d.after,d.newLine,false]]){
        if(value==null)continue;
        const ln=num==null?'':num+'  ';
        const visible=num==null?value:value.replace(/\r/g,'␍').replace(/\n$/,'↵');
        patch.append(node('pre',isOld?'rv-minus':'rv-plus',(isOld?'− ':'+ ')+ln+visible));
      }
    }
    body.append(patch);
  }
  for(const [title,parts] of [['对照 #'+against,data.left],['排查 #'+id,data.right]]){
    for(const part of parts){
      const detail=node('details','rv-full');
      detail.append(node('summary','',title+' · '+part.format+' · '+part.digest.slice(0,12)+' · 完整内容'));
      // 直接展示原始字符串，避免 JSON.parse 损失长整数精度。
      detail.append(node('pre','',part.content));
      detail.open=!against || ['ADDED','REMOVED'].includes(data.result);
      body.append(detail);
    }
  }
};
