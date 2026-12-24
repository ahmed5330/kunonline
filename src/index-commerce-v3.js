import workerV2 from './index-commerce-v2.js';
import {requirePermission,can} from './access-control.js';
import {resolveStoreScope} from './store-scope.js';

const json=(data,status=200)=>new Response(JSON.stringify(data),{status,headers:{'Content-Type':'application/json; charset=utf-8'}});
const now=()=>new Date().toISOString();
const id=p=>`${p}-${crypto.randomUUID().slice(0,8).toUpperCase()}`;
const num=v=>Number.isFinite(Number(v))?Number(v):0;
const round2=v=>Math.round((num(v)+Number.EPSILON)*100)/100;
export function codPeriod(url){
  const from=url.searchParams.get('from')||null,to=url.searchParams.get('to')||null;
  for(const value of [from,to])if(value&&(!/^\d{4}-\d{2}-\d{2}$/.test(value)||Number.isNaN(Date.parse(value+'T00:00:00Z'))||new Date(value+'T00:00:00Z').toISOString().slice(0,10)!==value))throw Object.assign(new Error('تاريخ فترة التسوية غير صالح'),{status:400,code:'COD_PERIOD_INVALID'});
  if(from&&to&&from>to)throw Object.assign(new Error('تاريخ البداية يجب أن يسبق النهاية'),{status:400,code:'COD_PERIOD_REVERSED'});
  return {from,to};
}

async function meFromBase(request,env,ctx){
  const u=new URL(request.url);u.pathname='/api/me';u.search='';
  const r=await workerV2.fetch(new Request(u,{method:'GET',headers:request.headers}),env,ctx);
  const data=await r.json().catch(()=>({}));
  if(!r.ok||!data?.role) throw Object.assign(new Error(data?.error||'محتاج تسجّل دخول'),{status:!r.ok?r.status:401});
  return data;
}
function targetClient(me,requested){
  if(me.role==='client'){
    if(requested&&String(requested)!==String(me.clientId)) throw Object.assign(new Error('مش مسموح'),{status:403});
    return me.clientId;
  }
  if(!requested) throw Object.assign(new Error('محتاج clientId'),{status:400});
  return requested;
}
function canFinanceWrite(me){return can(me,'cod','write');}
async function audit(env,me,clientId,storeId,action,entityType,entityId,metadata={}){
  try{
    await env.DB.prepare(`INSERT INTO audit_log (id,client_id,store_id,actor_user_id,actor_email,action,entity_type,entity_id,metadata_json,created_at) VALUES (?,?,?,?,?,?,?,?,?,?)`)
      .bind(id('AUD'),clientId,storeId||null,me.uid||null,me.email||null,action,entityType,entityId,JSON.stringify(metadata),now()).run();
  }catch(_){/* audit must not hide the primary response on preview */}
}

export function orderEconomics(o){
  const qty=Math.max(1,num(o.qty)||1);
  const gross=num(o.total);
  const discount=num(o.discount_amount);
  const refunds=num(o.refund_amount);
  // Cancelled, returned, and unconfirmed leads are not recognized operating sales; actual
  // shipping/handling already incurred remains a cost of doing business.
  const eligible=!['cancelled','returned','pending','no_answer','deferred'].includes(String(o.state||'').toLowerCase());
  const netRevenue=eligible?Math.max(0,gross-discount-refunds):0;
  // orders.product_cost stores the order-level COGS, not a unit cost.
  const cogs=eligible?Math.max(0,num(o.product_cost)):0;
  const shipping=Math.max(0,num(o.shipping_cost));
  const other=Math.max(0,num(o.other_cost));
  const contribution=netRevenue-cogs-shipping-other;
  return {gross,discount,refunds,netRevenue,cogs,shipping,other,contribution};
}
async function profitIntelligence(env,clientId,url){
  const from=url.searchParams.get('from');
  const to=url.searchParams.get('to');
  const groupBy=url.searchParams.get('groupBy')||'summary';
  const storeId=url.searchParams.get('storeId')||null;
  let sql='SELECT id,date,name,product,product_id,qty,total,discount_amount,refund_amount,product_cost,shipping_cost,other_cost,source,state FROM orders WHERE client_id=?';
  const binds=[clientId];
  if(storeId){sql+=' AND store_id=?';binds.push(storeId)}
  if(from){sql+=' AND date>=?';binds.push(from)}
  if(to){sql+=' AND date<=?';binds.push(to)}
  sql+=' AND NOT EXISTS (SELECT 1 FROM order_duplicate_links dup WHERE dup.duplicate_order_id=orders.id) ORDER BY date DESC LIMIT 5000';
  const {results}=await env.DB.prepare(sql).bind(...binds).all();
  const rows=(results||[]).map(o=>({...o,economics:orderEconomics(o)}));
  const sum=rows.reduce((a,o)=>{const e=o.economics;a.orders++;a.gross+=e.gross;a.discount+=e.discount;a.refunds+=e.refunds;a.netRevenue+=e.netRevenue;a.cogs+=e.cogs;a.shipping+=e.shipping;a.other+=e.other;a.contribution+=e.contribution;return a},{orders:0,gross:0,discount:0,refunds:0,netRevenue:0,cogs:0,shipping:0,other:0,contribution:0});
  let txSql=`SELECT COALESCE(SUM(CASE WHEN type='expense' AND LOWER(TRIM(COALESCE(category,''))) NOT IN ('مشتريات','مشتريات بضاعة','شراء بضاعة','مخزون','inventory purchase','stock purchase') THEN amount ELSE 0 END),0) expenses, COALESCE(SUM(CASE WHEN type='income' THEN amount ELSE 0 END),0) income FROM transactions WHERE ${storeId?'client_id=? AND store_id=?':'client_id=?'}`;
  const txBinds=[clientId];
  if(storeId)txBinds.push(storeId);
  if(from){txSql+=' AND date>=?';txBinds.push(from)}
  if(to){txSql+=' AND date<=?';txBinds.push(to)}
  const tx=await env.DB.prepare(txSql).bind(...txBinds).first();
  const operatingExpenses=num(tx?.expenses);
  const otherIncome=num(tx?.income);
  const netProfit=sum.contribution-operatingExpenses+otherIncome;
  const summary={...Object.fromEntries(Object.entries(sum).map(([k,v])=>[k,typeof v==='number'?round2(v):v])),operatingExpenses:round2(operatingExpenses),otherIncome:round2(otherIncome),netProfit:round2(netProfit),marginPct:sum.netRevenue?round2(netProfit/sum.netRevenue*100):0,profitBasis:'legacy_partial_order_contribution_minus_booked_transactions',reconciledWithAccounting:false,notice:'هذه مساهمة الطلبات بعد تكلفتها وحركاتها اليدوية، ولا تغني عن قائمة الأرباح والخسائر الرسمية في قسم المالية التي تشمل الإعلانات المتصلة ورسوم الإدارة'};
  if(groupBy==='summary') return {summary};
  const keyFor=o=>groupBy==='product'?(o.product_id||o.product||'غير محدد'):groupBy==='source'?(o.source||'غير محدد'):o.id;
  const groups=new Map();
  for(const o of rows){const key=String(keyFor(o));const g=groups.get(key)||{key,label:groupBy==='order'?o.id:groupBy==='product'?(o.product||key):key,orders:0,netRevenue:0,cogs:0,shipping:0,other:0,contribution:0};const e=o.economics;g.orders++;g.netRevenue+=e.netRevenue;g.cogs+=e.cogs;g.shipping+=e.shipping;g.other+=e.other;g.contribution+=e.contribution;groups.set(key,g)}
  const breakdown=[...groups.values()].map(g=>({...g,netRevenue:round2(g.netRevenue),cogs:round2(g.cogs),shipping:round2(g.shipping),other:round2(g.other),contribution:round2(g.contribution),marginPct:g.netRevenue?round2(g.contribution/g.netRevenue*100):0})).sort((a,b)=>b.contribution-a.contribution);
  return {summary,groupBy,breakdown};
}

export async function codCandidates(env,clientId,storeId,{from=null,to=null}={}){
  const binds=storeId?[clientId,storeId]:[clientId];
  let where=`o.client_id=? ${storeId?'AND o.store_id=?':''} AND o.state='signed' AND i.id IS NULL AND NOT EXISTS (SELECT 1 FROM order_duplicate_links dup WHERE dup.duplicate_order_id=o.id)`;
  if(/^\d{4}-\d{2}-\d{2}$/.test(String(from||''))){where+=' AND date(COALESCE(o.date,o.created_at))>=date(?)';binds.push(from);}
  if(/^\d{4}-\d{2}-\d{2}$/.test(String(to||''))){where+=' AND date(COALESCE(o.date,o.created_at))<=date(?)';binds.push(to);}
  const {results}=await env.DB.prepare(`SELECT o.id,o.store_id,o.date,o.name,o.awb,o.total,o.discount_amount,o.refund_amount,o.state,o.checkpoint FROM orders o LEFT JOIN cod_reconciliation_items i ON i.client_id=o.client_id AND i.store_id IS o.store_id AND i.order_id=o.id WHERE ${where} ORDER BY COALESCE(o.date,o.created_at) DESC LIMIT 500`).bind(...binds).all();
  return (results||[]).map(o=>({...o,expectedAmount:round2(Math.max(0,num(o.total)-num(o.discount_amount)-num(o.refund_amount)))}));
}
export async function listReconciliations(env,clientId,storeId,{from=null,to=null}={}){
  const binds=storeId?[clientId,storeId]:[clientId];
  let where=`client_id=? ${storeId?'AND store_id=?':''}`;
  if(/^\d{4}-\d{2}-\d{2}$/.test(String(from||''))){where+=' AND date(created_at)>=date(?)';binds.push(from);}
  if(/^\d{4}-\d{2}-\d{2}$/.test(String(to||''))){where+=' AND date(created_at)<=date(?)';binds.push(to);}
  const {results}=await env.DB.prepare(`SELECT id,store_id,provider,reference,status,expected_amount,actual_amount,difference,currency,reconciled_at,note,created_by,created_at,updated_at FROM cod_reconciliations WHERE ${where} ORDER BY created_at DESC LIMIT 200`).bind(...binds).all();
  return results||[];
}
export async function codPendingSummary(env,clientId,storeId,{from=null,to=null}={}){
  const binds=storeId?[clientId,storeId]:[clientId];
  let where=`o.client_id=? ${storeId?'AND o.store_id=?':''} AND o.state='signed' AND NOT EXISTS (SELECT 1 FROM order_duplicate_links dup WHERE dup.duplicate_order_id=o.id)`;
  if(/^\d{4}-\d{2}-\d{2}$/.test(String(from||''))){where+=' AND date(COALESCE(o.date,o.created_at))>=date(?)';binds.push(from);}
  if(/^\d{4}-\d{2}-\d{2}$/.test(String(to||''))){where+=' AND date(COALESCE(o.date,o.created_at))<=date(?)';binds.push(to);}
  const row=await env.DB.prepare(`SELECT COUNT(*) totalOrders,COALESCE(SUM(MAX(0,COALESCE(o.total,0)-COALESCE(o.discount_amount,0)-COALESCE(o.refund_amount,0))),0) totalExpected,COALESCE(SUM(CASE WHEN EXISTS (SELECT 1 FROM cod_reconciliation_items i WHERE i.client_id=o.client_id AND i.store_id IS o.store_id AND i.order_id=o.id) THEN 1 ELSE 0 END),0) inExistingReconciliation FROM orders o WHERE ${where}`).bind(...binds).first();
  return {ok:true,totalOrders:Number(row?.totalOrders)||0,totalExpected:round2(row?.totalExpected),inExistingReconciliation:Number(row?.inExistingReconciliation)||0,basis:'canonical_signed_not_collected_even_when_batch_open_or_disputed',scope:storeId||null,from:from||null,to:to||null};
}
export async function createReconciliation(request,env,me,clientId,storeId){
  if(!canFinanceWrite(me)) return json({error:'مش مسموح بتسوية التحصيلات'},403);
  const b=await request.json().catch(()=>({}));
  const orderIds=[...new Set((Array.isArray(b.orderIds)?b.orderIds:[]).map(String).filter(Boolean))];
  if(!orderIds.length) return json({error:'اختر طلبًا واحدًا على الأقل'},400);
  if(orderIds.length>200)return json({error:'الحد الأقصى لكل تسوية 200 طلب حفاظًا على سلامة المعاملة',code:'COD_BATCH_TOO_LARGE'},400);
  const placeholders=orderIds.map(()=>'?').join(',');
  const {results}=await env.DB.prepare(`SELECT o.id,o.store_id,o.awb,o.total,o.discount_amount,o.refund_amount,o.history FROM orders o LEFT JOIN cod_reconciliation_items i ON i.client_id=o.client_id AND i.store_id IS o.store_id AND i.order_id=o.id WHERE o.client_id=? ${storeId?'AND o.store_id=?':''} AND o.state='signed' AND i.id IS NULL AND NOT EXISTS (SELECT 1 FROM order_duplicate_links dup WHERE dup.duplicate_order_id=o.id) AND o.id IN (${placeholders})`).bind(...(storeId?[clientId,storeId,...orderIds]:[clientId,...orderIds])).all();
  if((results||[]).length!==orderIds.length) return json({error:'بعض الطلبات غير متاحة للتسوية أو تمت تسويتها سابقًا'},400);
  const batchStoreIds=[...new Set((results||[]).map(o=>String(o.store_id||'')))];
  if(batchStoreIds.length!==1||!batchStoreIds[0])return json({error:'لا يمكن تسوية طلبات من متاجر مختلفة في دفعة واحدة',code:'COD_MIXED_STORES'},400);
  const batchStoreId=batchStoreIds[0];
  const grossExpected=round2((results||[]).reduce((s,o)=>s+Math.max(0,num(o.total)-num(o.discount_amount)-num(o.refund_amount)),0));
  const hasActual=b.actualAmount!==undefined&&b.actualAmount!==null&&b.actualAmount!=='';
  if(hasActual&&(typeof b.actualAmount==='boolean'||!Number.isFinite(Number(b.actualAmount))||Number(b.actualAmount)<0))return json({error:'المبلغ المحصل يجب أن يكون رقمًا صحيحًا وغير سالب',code:'COD_AMOUNT_INVALID'},400);
  const actual=hasActual?round2(Number(b.actualAmount)):null;
  // Support net-of-fee COD deposits: validate explicit shipping/COD deductions or auto-match carrier shipping cost.
  const deductionFields=[b.shippingDeductions,b.codFeeDeductions,b.otherDeductions,b.deductions];
  for(const raw of deductionFields){
    if(raw!==undefined&&raw!==null&&raw!==''&&(typeof raw==='boolean'||!Number.isFinite(Number(raw))||Number(raw)<0)){
      return json({error:'قيمة الخصومات/مصاريف الشحن يجب أن تكون رقمًا غير سالب',code:'COD_DEDUCTION_INVALID'},400);
    }
  }
  const explicitDeductions=round2(deductionFields.reduce((s,v)=>s+(v!==undefined&&v!==null&&v!==''?Number(v):0),0));
  const carrierShipByOrder=new Map();
  let carrierShippingTotal=0;
  try{
    const {results:shipRows=[]}=await env.DB.prepare(`SELECT id,shipping_cost,carrier_shipping_cost FROM orders WHERE client_id=? AND id IN (${placeholders})`).bind(clientId,...orderIds).all();
    for(const sr of shipRows){
      const cost=sr.carrier_shipping_cost!==null&&sr.carrier_shipping_cost!==undefined?Math.max(0,num(sr.carrier_shipping_cost)):Math.max(0,num(sr.shipping_cost));
      carrierShipByOrder.set(String(sr.id),round2(cost));
      carrierShippingTotal=round2(carrierShippingTotal+cost);
    }
  }catch(_){/* minimal schema without carrier shipping columns */}
  let deductionsApplied=0,netExpected=grossExpected,deductionMode='gross';
  if(explicitDeductions>0){
    deductionsApplied=explicitDeductions;
    netExpected=Math.max(0,round2(grossExpected-deductionsApplied));
    deductionMode='explicit_deductions';
  }else if(actual!==null&&carrierShippingTotal>0&&Math.abs(actual-Math.max(0,round2(grossExpected-carrierShippingTotal)))<0.01){
    deductionsApplied=carrierShippingTotal;
    netExpected=Math.max(0,round2(grossExpected-deductionsApplied));
    deductionMode='net_of_carrier_shipping';
  }
  const expected=netExpected;
  const difference=actual===null?null:round2(actual-expected);
  const status=actual===null?'open':Math.abs(difference)<0.01?'reconciled':'disputed';
  const rid=id('COD'),ts=now();
  const stmts=[env.DB.prepare(`INSERT INTO cod_reconciliations (id,client_id,store_id,provider,reference,status,expected_amount,actual_amount,difference,currency,reconciled_at,note,created_by,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)`).bind(rid,clientId,batchStoreId,b.provider||null,b.reference||null,status,expected,actual,difference,b.currency||'EGP',status==='reconciled'?ts:null,b.note||'',me.email||me.uid||'',ts,ts)];
  let allocatedActual=0;
  const rowsList=results||[];
  for(let idx=0;idx<rowsList.length;idx++){
    const o=rowsList[idx];
    const itemGross=round2(Math.max(0,num(o.total)-num(o.discount_amount)-num(o.refund_amount)));
    let itemNetExpected=itemGross;
    if(deductionMode==='net_of_carrier_shipping'){
      itemNetExpected=Math.max(0,round2(itemGross-(carrierShipByOrder.get(String(o.id))||0)));
    }else if(deductionsApplied>0&&grossExpected>0){
      itemNetExpected=idx===rowsList.length-1?Math.max(0,round2(expected-allocatedActual)):Math.max(0,round2(itemGross-(deductionsApplied*(itemGross/grossExpected))));
    }
    const itemStatus=status==='reconciled'?'reconciled':status==='disputed'?'disputed':'pending';
    const itemActual=status==='reconciled'?(idx===rowsList.length-1?round2(actual-allocatedActual):itemNetExpected):null;
    if(itemActual!==null)allocatedActual=round2(allocatedActual+itemActual);
    stmts.push(env.DB.prepare(`INSERT INTO cod_reconciliation_items (id,reconciliation_id,client_id,store_id,order_id,awb,expected_amount,actual_amount,difference,status,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)`).bind(id('CODI'),rid,clientId,batchStoreId,o.id,o.awb||null,itemNetExpected,itemActual,status==='reconciled'?0:null,itemStatus,ts));
    if(status==='reconciled'){
      let history=[];try{history=JSON.parse(o.history||'[]')}catch{}
      history.push({state:'collected',at:ts,note:`COD reconciliation ${rid}${deductionsApplied>0?` (net after ${deductionsApplied} deductions)`:''}`});
      stmts.push(env.DB.prepare("UPDATE orders SET state='collected',collected_at=?,collected_amount=?,checkpoint='تم التحصيل عبر تسوية COD',history=? WHERE id=? AND client_id=? AND store_id IS ? AND state='signed'").bind(ts,itemActual,JSON.stringify(history),o.id,clientId,batchStoreId));
    }
  }
  await env.DB.batch(stmts);
  await audit(env,me,clientId,batchStoreId,'cod_reconciliation.create','cod_reconciliation',rid,{orderCount:orderIds.length,grossExpected,deductionsApplied,deductionMode,expected,actual,difference,status});
  return json({ok:true,id:rid,status,storeId:batchStoreId,grossExpectedAmount:grossExpected,deductionsAmount:deductionsApplied,deductionMode,expectedAmount:expected,actualAmount:actual,difference},201);
}

export async function resolveReconciliation(request,env,me,clientId,storeId,reconciliationId){
  if(!canFinanceWrite(me)) return json({error:'مش مسموح بتسوية التحصيلات'},403);
  const b=await request.json().catch(()=>({}));
  const batch=await env.DB.prepare(`SELECT * FROM cod_reconciliations WHERE id=? AND client_id=?${storeId?' AND store_id=?':''} LIMIT 1`).bind(...(storeId?[reconciliationId,clientId,storeId]:[reconciliationId,clientId])).first();
  if(!batch)return json({error:'دفعة التسوية غير موجودة',code:'COD_BATCH_NOT_FOUND'},404);
  if(batch.status==='reconciled')return json({error:'دفعة التسوية مغلقة ومطابقة بالفعل',code:'COD_ALREADY_RECONCILED'},409);
  const {results:items=[]}=await env.DB.prepare('SELECT i.*,o.history,o.state order_state FROM cod_reconciliation_items i JOIN orders o ON o.id=i.order_id AND o.client_id=i.client_id WHERE i.reconciliation_id=? AND i.client_id=?').bind(reconciliationId,clientId).all();
  const hasActual=b.actualAmount!==undefined&&b.actualAmount!==null&&b.actualAmount!=='';
  if(!hasActual||typeof b.actualAmount==='boolean'||!Number.isFinite(Number(b.actualAmount))||Number(b.actualAmount)<0)return json({error:'المبلغ المحصل الفعلي مطلوب وغير سالب',code:'COD_AMOUNT_INVALID'},400);
  const deductions=b.deductions!==undefined&&b.deductions!==null&&b.deductions!==''?round2(Number(b.deductions)):0;
  if(!Number.isFinite(deductions)||deductions<0)return json({error:'قيمة الخصومات غير صالحة',code:'COD_DEDUCTION_INVALID'},400);
  const actual=round2(Number(b.actualAmount));
  const netExpected=Math.max(0,round2(num(batch.expected_amount)-deductions));
  const difference=round2(actual-netExpected);
  const forceApprove=b.approveDifference===true;
  const nextStatus=(Math.abs(difference)<0.01||forceApprove)?'reconciled':'disputed';
  const ts=now();
  const stmts=[env.DB.prepare('UPDATE cod_reconciliations SET status=?,expected_amount=?,actual_amount=?,difference=?,reconciled_at=?,note=?,updated_at=? WHERE id=? AND client_id=?').bind(nextStatus,netExpected,actual,difference,nextStatus==='reconciled'?ts:null,String(b.note??batch.note??''),ts,reconciliationId,clientId)];
  const totalItemExpected=round2(items.reduce((s,it)=>s+num(it.expected_amount),0));
  let allocated=0;
  for(let i=0;i<items.length;i++){
    const it=items[i];
    const itemActual=nextStatus==='reconciled'?(i===items.length-1?round2(actual-allocated):(totalItemExpected>0?round2(actual*(num(it.expected_amount)/totalItemExpected)):round2(actual/Math.max(1,items.length)))):null;
    if(itemActual!==null)allocated=round2(allocated+itemActual);
    stmts.push(env.DB.prepare('UPDATE cod_reconciliation_items SET actual_amount=?,difference=?,status=? WHERE id=? AND client_id=?').bind(itemActual,itemActual===null?null:round2(itemActual-num(it.expected_amount)),nextStatus,it.id,clientId));
    if(nextStatus==='reconciled'&&it.order_state==='signed'){
      let history=[];try{history=JSON.parse(it.history||'[]')}catch{}
      history.push({state:'collected',at:ts,note:`COD reconciliation resolved ${reconciliationId}`});
      stmts.push(env.DB.prepare("UPDATE orders SET state='collected',collected_at=?,collected_amount=?,checkpoint='تم التحصيل عبر تسوية COD',history=? WHERE id=? AND client_id=? AND state='signed'").bind(ts,itemActual,JSON.stringify(history),it.order_id,clientId));
    }
  }
  await env.DB.batch(stmts);
  await audit(env,me,clientId,batch.store_id,'cod_reconciliation.resolve','cod_reconciliation',reconciliationId,{actual,deductions,netExpected,difference,status:nextStatus});
  return json({ok:true,id:reconciliationId,status:nextStatus,expectedAmount:netExpected,actualAmount:actual,difference});
}

async function fetchV3(request,env,ctx){
  const url=new URL(request.url),path=url.pathname;
  try{
    if(path==='/api/profit-intelligence'&&request.method==='GET'){
      const me=await meFromBase(request,env,ctx);requirePermission(me,'profit','read');const clientId=targetClient(me,url.searchParams.get('clientId')||(me.role==='client'?me.clientId:null));const scope=await resolveStoreScope(env,me,clientId,url.searchParams.get('storeId')||request.headers.get('X-Kun-Store-Id')||null,{write:false});if(scope.storeId)url.searchParams.set('storeId',scope.storeId);return json(await profitIntelligence(env,clientId,url));
    }
    if(path==='/api/cod-reconciliation/candidates'&&request.method==='GET'){
      const me=await meFromBase(request,env,ctx);requirePermission(me,'cod','read');const clientId=targetClient(me,url.searchParams.get('clientId')||(me.role==='client'?me.clientId:null));const scope=await resolveStoreScope(env,me,clientId,url.searchParams.get('storeId')||request.headers.get('X-Kun-Store-Id')||null,{write:false});return json(await codCandidates(env,clientId,scope.storeId,codPeriod(url)));
    }
    if(path==='/api/cod-reconciliation/summary'&&request.method==='GET'){
      const me=await meFromBase(request,env,ctx);requirePermission(me,'cod','read');const clientId=targetClient(me,url.searchParams.get('clientId')||(me.role==='client'?me.clientId:null));const scope=await resolveStoreScope(env,me,clientId,url.searchParams.get('storeId')||request.headers.get('X-Kun-Store-Id')||null,{write:false});
      return json(await codPendingSummary(env,clientId,scope.storeId,codPeriod(url)));
    }
    if(path==='/api/cod-reconciliation'&&request.method==='GET'){
      const me=await meFromBase(request,env,ctx);requirePermission(me,'cod','read');const clientId=targetClient(me,url.searchParams.get('clientId')||(me.role==='client'?me.clientId:null));const scope=await resolveStoreScope(env,me,clientId,url.searchParams.get('storeId')||request.headers.get('X-Kun-Store-Id')||null,{write:false});return json(await listReconciliations(env,clientId,scope.storeId,codPeriod(url)));
    }
    if(path==='/api/cod-reconciliation'&&request.method==='POST'){
      const me=await meFromBase(request,env,ctx);requirePermission(me,'cod','write');const b=await request.clone().json().catch(()=>({}));const clientId=targetClient(me,b.clientId||b.client_id||(me.role==='client'?me.clientId:null));const scope=await resolveStoreScope(env,me,clientId,b.storeId||b.store_id||url.searchParams.get('storeId')||request.headers.get('X-Kun-Store-Id')||null,{write:true});return createReconciliation(new Request(request.url,{method:'POST',headers:request.headers,body:JSON.stringify(b)}),env,me,clientId,scope.storeId);
    }
    const resolveMatch=path.match(/^\/api\/cod-reconciliation\/([^/]+)\/resolve$/);
    if(resolveMatch&&request.method==='PATCH'){
      const me=await meFromBase(request,env,ctx);requirePermission(me,'cod','write');const b=await request.clone().json().catch(()=>({}));const clientId=targetClient(me,b.clientId||b.client_id||(me.role==='client'?me.clientId:null));const scope=await resolveStoreScope(env,me,clientId,b.storeId||b.store_id||url.searchParams.get('storeId')||request.headers.get('X-Kun-Store-Id')||null,{write:true});return resolveReconciliation(new Request(request.url,{method:'PATCH',headers:request.headers,body:JSON.stringify(b)}),env,me,clientId,scope.storeId,decodeURIComponent(resolveMatch[1]));
    }
    return workerV2.fetch(request,env,ctx);
  }catch(e){return json({error:e.message||'حدث خطأ',code:e.code||'FINANCE_ROUTE_ERROR'},e.status||500);}
}

export default {fetch:fetchV3,scheduled(controller,env,ctx){return workerV2.scheduled?.(controller,env,ctx);}};
