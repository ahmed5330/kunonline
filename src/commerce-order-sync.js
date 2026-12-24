import {readConnectionSecrets} from './integration-provider-validation.js';
import {providerById} from './provider-registry.js';
import {mutateEasyOrdersConfig} from './easyorders-connection-config.js';

const text=v=>String(v??'').trim(),now=()=>new Date().toISOString();
const MODES=[
  {id:'all',label:'مزامنة كل الطلبات'},
  {id:'month',label:'آخر شهر'},
  {id:'seven_days',label:'آخر 7 أيام'},
  {id:'day',label:'آخر يوم'},
  {id:'since_connection',label:'بدءًا من الربط'}
];
export const mapEasyOrdersStatus=value=>({pending:'pending',confirmed:'confirmed',processing:'preparing',preparing:'preparing',shipped:'shipped',delivered:'signed',signed:'signed',paid:'collected',collected:'collected',cancelled:'cancelled',canceled:'cancelled',returned:'returned',refunded:'returned'})[text(value).toLowerCase()]||'pending';
const checkpoint=state=>({pending:'جاري التأكيد',confirmed:'تم التأكيد',preparing:'جاري التجهيز',shipped:'تم الشحن',signed:'تم التسليم',collected:'تم التحصيل',cancelled:'ملغي',returned:'مرتجع'}[state]||state);
const safeEqual=(a,b)=>{a=text(a);b=text(b);if(a.length!==b.length)return false;let diff=0;for(let i=0;i<a.length;i++)diff|=a.charCodeAt(i)^b.charCodeAt(i);return diff===0;};
function parseConfig(row){try{return JSON.parse(row?.config_json||'{}')}catch{return {};}}
function scopes(row,provider){try{const saved=JSON.parse(row?.scopes_json||'[]');return Array.isArray(saved)&&saved.length?saved:provider.capabilities;}catch{return provider.capabilities;}}
function cairoParts(value){
  const date=value instanceof Date?value:new Date(value);
  if(Number.isNaN(date.getTime()))return null;
  const parts=new Intl.DateTimeFormat('en-US',{timeZone:'Africa/Cairo',year:'numeric',month:'2-digit',day:'2-digit'}).formatToParts(date),get=type=>parts.find(x=>x.type===type)?.value||'';
  const y=get('year'),m=get('month'),d=get('day');return y&&m&&d?`${y}-${m}-${d}`:null;
}
export function easyOrdersBusinessDate(value){
  const raw=text(value);
  if(/^\d{4}-\d{2}-\d{2}$/.test(raw))return raw;
  return cairoParts(raw||now())||cairoParts(new Date())||now().slice(0,10);
}
async function hmacHex(value,secret){const key=await crypto.subtle.importKey('raw',new TextEncoder().encode(secret),{name:'HMAC',hash:'SHA-256'},false,['sign']),sig=await crypto.subtle.sign('HMAC',key,new TextEncoder().encode(value));return [...new Uint8Array(sig)].map(b=>b.toString(16).padStart(2,'0')).join('');}
async function routeToken(env,connection){const secret=text(env.EASYORDERS_WEBHOOK_ROUTE_SECRET||env.SESSION_SECRET);if(!secret)throw Object.assign(new Error('Webhook route secret غير متاح'),{status:500,code:'EASYORDERS_WEBHOOK_ROUTE_SECRET_MISSING'});return hmacHex(`easyorders:${connection.client_id}:${connection.id}`,secret);}
export async function easyOrdersWebhookPath(env,connection){return `/webhooks/easyorders/${encodeURIComponent(connection.id)}/${await routeToken(env,connection)}`;}
async function defaultStoreId(env,clientId){const row=await env.DB.prepare("SELECT id FROM stores WHERE client_id=? AND status='active' ORDER BY is_default DESC,created_at LIMIT 1").bind(clientId).first();return row?.id||null;}
async function resolveKunStoreId(env,connection){const config=parseConfig(connection),configured=text(config.kunStoreId||config.storeId);if(configured){const found=await env.DB.prepare("SELECT id FROM stores WHERE id=? AND client_id=? AND status='active'").bind(configured,connection.client_id).first();if(found)return found.id;}const fallback=await defaultStoreId(env,connection.client_id);if(fallback&&!configured){
    const saved=await mutateEasyOrdersConfig(env,connection,current=>({
      ...current,kunStoreId:text(current.kunStoreId||current.storeId)||fallback
    }));
    const selected=text(saved.kunStoreId||saved.storeId);
    if(selected!==fallback){
      const found=await env.DB.prepare("SELECT id FROM stores WHERE id=? AND client_id=? AND status='active'")
        .bind(selected,connection.client_id).first();
      if(!found)throw Object.assign(new Error('ربط Easy Orders تغيّر إلى متجر غير نشط'),{status:409,code:'EASYORDERS_STORE_CHANGED'});
      return found.id;
    }
  }return fallback;}
function normalizePhone(raw){let d=text(raw).replace(/[^\d]/g,'');if(d.startsWith('0020'))d='0'+d.slice(4);else if(d.startsWith('20')&&d.length===12)d='0'+d.slice(2);else if(d.startsWith('00966'))d='0'+d.slice(5);else if(d.startsWith('966')&&d.length===12)d='0'+d.slice(3);return d||null;}

export async function orderSyncProviders(env,clientId,storeId){
  const {results=[]}=await env.DB.prepare("SELECT * FROM store_connections WHERE client_id=? AND status='connected' ORDER BY updated_at DESC").bind(clientId).all(),out=[];
  for(const row of results){
    const provider=providerById(row.provider);if(!provider||provider.category!=='commerce'||!scopes(row,provider).includes('orders.read'))continue;
    const config=parseConfig(row),bound=text(config.kunStoreId||config.storeId);if(storeId&&bound&&bound!==storeId)continue;
    const historical=row.provider!=='easyorders';
    out.push({connectionId:row.id,provider:row.provider,name:provider.name,label:`مزامنة من ${provider.name}`,externalStoreId:row.external_store_id||null,webhookUrl:row.provider==='easyorders'?await easyOrdersWebhookPath(env,row):null,modes:MODES.map(x=>({...x,supported:x.id==='since_connection'||historical})),historicalSupported:historical,note:historical?null:'Easy Orders Public API الحالي لا يوفّر قائمة الطلبات التاريخية. الطلبات الجديدة وتغيّر حالتها تصل عبر Webhook بدءًا من الربط.'});
  }
  return out;
}

export async function startOrderSync(env,{clientId,storeId,providerId,mode}){
  const provider=(await orderSyncProviders(env,clientId,storeId)).find(x=>x.provider===providerId);if(!provider)throw Object.assign(new Error('هذا المزود غير متصل أو لا يدعم orders.read'),{status:409,code:'ORDER_SYNC_NOT_AVAILABLE'});
  if(!MODES.some(x=>x.id===mode))throw Object.assign(new Error('نطاق المزامنة غير صحيح'),{status:400,code:'ORDER_SYNC_MODE_INVALID'});
  if(providerId==='easyorders'&&mode!=='since_connection')throw Object.assign(new Error('Easy Orders لا يوفّر حاليًا قائمة الطلبات التاريخية عبر Public API. اختر «بدءًا من الربط» لتفعيل استقبال الطلبات الجديدة عبر Webhook.'),{status:409,code:'EASYORDERS_HISTORICAL_ORDERS_UNAVAILABLE'});
  const row=await env.DB.prepare('SELECT * FROM store_connections WHERE id=? AND client_id=?').bind(provider.connectionId,clientId).first(),resolvedStoreId=storeId||await defaultStoreId(env,clientId),config={...parseConfig(row),orderSyncMode:mode,orderSyncStartedAt:now(),kunStoreId:resolvedStoreId||null};
  if(!resolvedStoreId)throw Object.assign(new Error('لا يوجد متجر/فرع نشط لربط طلبات Easy Orders به'),{status:409,code:'ORDER_SYNC_STORE_REQUIRED'});
  await mutateEasyOrdersConfig(env,row,current=>({
    ...current,orderSyncMode:mode,orderSyncStartedAt:now(),kunStoreId:resolvedStoreId
  }),{lastError:null});
  return {ok:true,provider:providerId,mode,live:providerId==='easyorders',webhookUrl:providerId==='easyorders'?await easyOrdersWebhookPath(env,row):provider.webhookUrl,connectionId:provider.connectionId,message:providerId==='easyorders'?'تم تفعيل استقبال الطلبات الجديدة. انسخ رابط Webhook إلى Easy Orders، ثم احفظ الـSecret الذي يولده Easy Orders داخل Kun Online.':'بدأت مزامنة الطلبات.'};
}

async function verifyWebhook(env,connection,sent,{trustedInternalRecovery=false}={}){
  if(trustedInternalRecovery)return;
  let secrets={};
  try{secrets=await readConnectionSecrets(env,connection.client_id,connection.id);}
  catch(error){
    if(env.EASYORDERS_WEBHOOK_SECRET){secrets={};}
    else throw Object.assign(new Error('تعذر التحقق من سر Easy Orders Webhook'),{status:401,code:'EASYORDERS_WEBHOOK_SECRET_UNREADABLE'});
  }
  const expected=text(secrets.webhook_secret||env.EASYORDERS_WEBHOOK_SECRET);
  if(!expected)throw Object.assign(new Error('Webhook secret غير مهيأ لهذا الربط — احفظه في إعدادات Easy Orders أولًا'),{status:401,code:'EASYORDERS_WEBHOOK_SECRET_REQUIRED'});
  if(!safeEqual(sent,expected))throw Object.assign(new Error('Webhook secret غير صحيح'),{status:401,code:'EASYORDERS_WEBHOOK_SECRET_INVALID'});
}
async function verifyRoute(env,connection,sent){const expected=await routeToken(env,connection);if(!safeEqual(sent,expected))throw Object.assign(new Error('Webhook URL غير صالح لهذا الربط'),{status:401,code:'EASYORDERS_WEBHOOK_ROUTE_INVALID'});}
export async function verifyEasyOrdersWebhookRequest(env,{connectionId,routeToken:sentRouteToken,secret=''}){
  const connection=await env.DB.prepare("SELECT * FROM store_connections WHERE id=? AND provider='easyorders' AND status='connected'").bind(connectionId).first();
  if(!connection)throw Object.assign(new Error('ربط Easy Orders غير موجود أو غير متصل'),{status:404,code:'EASYORDERS_CONNECTION_NOT_FOUND'});
  await verifyRoute(env,connection,sentRouteToken);
  await verifyWebhook(env,connection,secret);
  return connection;
}
async function bindExternalStore(env,connection,externalStoreId){const incoming=text(externalStoreId);if(!incoming)return;const current=text(connection.external_store_id),placeholder=!current||current===connection.id||/^CON-/i.test(current);if(!placeholder&&current!==incoming)throw Object.assign(new Error('Webhook وصل من Easy Orders Store مختلف عن المتجر المرتبط'),{status:409,code:'EASYORDERS_STORE_MISMATCH'});if(current!==incoming){await env.DB.prepare('UPDATE store_connections SET external_store_id=?,updated_at=? WHERE id=? AND client_id=?').bind(incoming,now(),connection.id,connection.client_id).run();connection.external_store_id=incoming;}}
async function customer(env,connection,p,storeId){const phone=normalizePhone(p.phone);if(!phone)return null;const existing=await env.DB.prepare('SELECT id FROM customers WHERE client_id=? AND store_id IS ? AND phone=? LIMIT 1').bind(connection.client_id,storeId||null,phone).first();if(existing)return existing.id;const id=`CUS-${crypto.randomUUID().slice(0,8).toUpperCase()}`;await env.DB.prepare('INSERT INTO customers (id,client_id,store_id,name,phone,gov,address,tags,note,created_at) VALUES (?,?,?,?,?,?,?,?,?,?)').bind(id,connection.client_id,storeId||null,text(p.full_name),phone,text(p.government),text(p.address),'[]','',now()).run();return id;}
async function upsertEasyOrder(env,connection,p,{createOnly=false}={}){
  const items=Array.isArray(p.cart_items)?p.cart_items:[],state=mapEasyOrdersStatus(p.status),qty=items.reduce((s,x)=>s+(Number(x.quantity)||1),0)||1,product=items.map(x=>text(x?.product?.name)).filter(Boolean).join(' + '),notes=items.flatMap(x=>(x?.variant?.variation_props||[]).map(v=>`${text(v.variation)}: ${text(v.variation_prop)}`)).filter(Boolean).join('، '),storeId=await resolveKunStoreId(env,connection),createdAt=text(p.created_at)||now(),orderDate=easyOrdersBusinessDate(createdAt);
  if(!storeId)throw Object.assign(new Error('تعذر تحديد متجر Kun Online الذي يستقبل الطلب'),{status:409,code:'EASYORDERS_KUN_STORE_UNBOUND'});
  // Easy Orders IDs are external IDs and need not be globally unique across
  // independent Kun clients/stores. Never let ON CONFLICT(id) overwrite an
  // unrelated tenant or store. Preserve legacy IDs when already assigned.
  const externalId=text(p.id),ref=`easyorders:${externalId}`;
  const existing=await env.DB.prepare('SELECT id,store_id FROM orders WHERE client_id=? AND (id=? OR ref=?) AND (store_id=? OR store_id IS NULL) LIMIT 1')
    .bind(connection.client_id,externalId,ref,storeId).first();
  // Old records with no store assignment cannot be attributed safely to a
  // specific storefront. Historical replay must stop for operator review
  // instead of silently classifying them as already imported.
  if(createOnly&&existing&&!text(existing.store_id))
    throw Object.assign(new Error('Unscoped legacy Easy Orders record requires operator review'),{
      status:409,code:'EASYORDERS_RECOVERY_LEGACY_ORDER_AMBIGUOUS'});
  const global=existing?null:await env.DB.prepare('SELECT id,client_id,store_id FROM orders WHERE id=? LIMIT 1').bind(externalId).first();
  const collision=Boolean(global&&(text(global.client_id)!==text(connection.client_id)||text(global.store_id)!==text(storeId)));
  const fingerprint=collision?await crypto.subtle.digest('SHA-256',new TextEncoder().encode([connection.client_id,storeId,connection.id,externalId].join(':'))):null;
  const scopedId=collision?'EO-'+Array.from(new Uint8Array(fingerprint),b=>b.toString(16).padStart(2,'0')).join('').slice(0,32):externalId;
  const id=existing?.id||scopedId;
  // A historical recovery must never modify existing live order fields or
  // status. Precheck avoids even touching its customer record in normal case;
  // SQLite insert-only semantics below also handle concurrent webhooks safely.
  if(createOnly&&existing)return {
    ok:true,event:'order-existing',id:existing.id,clientId:connection.client_id,
    storeId,skippedExisting:true
  };
  const customerId=await customer(env,connection,p,storeId);
  const upsertSql=`INSERT INTO orders (id,client_id,store_id,ref,customer_id,date,name,phone,gov,address,product,product_note,unit_price,qty,total,product_cost,shipping_cost,source,note,state,checkpoint,contact_log,history,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET store_id=COALESCE(orders.store_id,excluded.store_id),customer_id=COALESCE(excluded.customer_id,orders.customer_id),date=excluded.date,name=excluded.name,phone=excluded.phone,gov=excluded.gov,address=excluded.address,product=excluded.product,product_note=excluded.product_note,unit_price=excluded.unit_price,qty=excluded.qty,total=excluded.total,product_cost=excluded.product_cost,shipping_cost=excluded.shipping_cost,state=CASE WHEN orders.state IN ('no_answer','deferred') THEN orders.state WHEN (orders.state IN ('shipped','signed','collected','returned','cancelled') AND excluded.state IN ('pending','confirmed','preparing')) OR (orders.state IN ('confirmed','preparing') AND excluded.state='pending') THEN orders.state ELSE excluded.state END,checkpoint=CASE WHEN orders.state IN ('no_answer','deferred') THEN orders.checkpoint WHEN (orders.state IN ('shipped','signed','collected','returned','cancelled') AND excluded.state IN ('pending','confirmed','preparing')) OR (orders.state IN ('confirmed','preparing') AND excluded.state='pending') THEN orders.checkpoint ELSE excluded.checkpoint END WHERE orders.client_id=excluded.client_id AND (orders.store_id=excluded.store_id OR orders.store_id IS NULL)`;
  const statement=createOnly
    ? upsertSql.split(' ON CONFLICT(id) DO UPDATE')[0]+' ON CONFLICT(id) DO NOTHING'
    : upsertSql;
  const writeOrder=candidateId=>env.DB.prepare(statement).bind(candidateId,connection.client_id,storeId,ref,customerId,orderDate,text(p.full_name),normalizePhone(p.phone)||text(p.phone),text(p.government),text(p.address),product,notes,items.length===1?Number(items[0].price)||0:0,qty,Number(p.total_cost)||0,Number(p.cost)||0,Number(p.shipping_cost)||0,'المتجر (Easy Orders)','',state,checkpoint(state),'[]',JSON.stringify([{state,at:createdAt,source:'easyorders-webhook'}]),createdAt).run();
  let savedId=id,result=await writeOrder(savedId);
  if(result?.success===false)throw Object.assign(new Error('Easy Orders order write failed'),{status:503,code:'EASYORDERS_ORDER_WRITE_FAILED'});
  if(result?.meta?.changes===0&&savedId===externalId&&!existing){
    // Two connections may both see an unused external ID before either
    // inserts. A losing webhook must retry with its deterministic scoped ID
    // instead of returning HTTP 409 and silently losing that order.
    const conflicting=await env.DB.prepare('SELECT client_id,store_id FROM orders WHERE id=? LIMIT 1')
      .bind(externalId).first();
    if(conflicting&&(text(conflicting.client_id)!==text(connection.client_id)||text(conflicting.store_id)!==text(storeId))){
      const digest=await crypto.subtle.digest('SHA-256',
        new TextEncoder().encode([connection.client_id,storeId,connection.id,externalId].join(':')));
      savedId='EO-'+Array.from(new Uint8Array(digest),b=>b.toString(16).padStart(2,'0')).join('').slice(0,32);
      result=await writeOrder(savedId);
    }
  }
  if(createOnly&&result?.meta?.changes===0){
    // Another webhook imported this ID between read and insert. A concurrent
    // replay must report "already in Kun" instead of overwriting its state.
    const won=await env.DB.prepare('SELECT id FROM orders WHERE client_id=? AND (id=? OR ref=?) AND store_id=? LIMIT 1')
      .bind(connection.client_id,externalId,ref,storeId).first();
    if(won)return {ok:true,event:'order-existing',id:won.id,
      clientId:connection.client_id,storeId,skippedExisting:true};
  }
  if(result?.success===false||result?.meta?.changes===0)
    throw Object.assign(new Error('Easy Orders order ID conflict; no cross-store overwrite'),{
      status:409,code:'EASYORDERS_ORDER_ID_COLLISION'});
  await env.DB.prepare('UPDATE store_connections SET last_sync_at=?,last_error=NULL,updated_at=? WHERE id=? AND client_id=?').bind(now(),now(),connection.id,connection.client_id).run();return {ok:true,event:'order-created',id:savedId,clientId:connection.client_id,storeId,date:orderDate};
}

export async function handleEasyOrdersWebhook(request,env,{connectionId=null,routeToken:sentRouteToken='',createOnly=false,trustedInternalRecovery=false}={}){
  const payload=await request.clone().json().catch(()=>({})),sent=request.headers.get('secret')||'';
  let connection=null;
  if(connectionId){
    connection=await env.DB.prepare("SELECT * FROM store_connections WHERE id=? AND provider='easyorders' AND status='connected'").bind(connectionId).first();
    if(!connection)throw Object.assign(new Error('ربط Easy Orders غير موجود أو غير متصل'),{status:404,code:'EASYORDERS_CONNECTION_NOT_FOUND'});
    await verifyRoute(env,connection,sentRouteToken);
  }
  if(createOnly&&payload.event_type==='order-status-update')
    throw Object.assign(new Error('Historical replay never updates existing status'),{status:409,code:'EASYORDERS_REPLAY_CREATE_ONLY'});
  if(payload.event_type==='order-status-update'){
    if(!connection){const row=await env.DB.prepare("SELECT client_id FROM orders WHERE id=? OR ref=? LIMIT 1").bind(text(payload.order_id),`easyorders:${text(payload.order_id)}`).first();if(!row)return null;connection=await env.DB.prepare("SELECT * FROM store_connections WHERE client_id=? AND provider='easyorders' AND status='connected' ORDER BY updated_at DESC LIMIT 1").bind(row.client_id).first();if(!connection)return null;}
    await verifyWebhook(env,connection,sent,{trustedInternalRecovery});
    if(payload.store_id)await bindExternalStore(env,connection,payload.store_id);
    const connectedStoreId=await resolveKunStoreId(env,connection);
    if(!connectedStoreId)throw Object.assign(new Error('لا يوجد متجر مرتبط لتحديث حالة Easy Orders'),{status:409,code:'EASYORDERS_KUN_STORE_UNBOUND'});
    const row=await env.DB.prepare("SELECT id FROM orders WHERE client_id=? AND (id=? OR ref=?) AND (store_id=? OR store_id IS NULL) LIMIT 1")
      .bind(connection.client_id,text(payload.order_id),`easyorders:${text(payload.order_id)}`,connectedStoreId).first();if(!row)return {ok:true,event:'status-update',ignored:true,note:'الأوردر غير موجود بعد'};
    const state=mapEasyOrdersStatus(payload.new_status);
    // A delayed Easy Orders callback must not undo confirmation or J&T handoff.
    // Compare atomically in SQLite: two staff/sync actions may arrive together.
    await env.DB.prepare(`UPDATE orders SET
      state=CASE WHEN state IN ('no_answer','deferred') THEN state
        WHEN (state IN ('shipped','signed','collected','returned','cancelled') AND ? IN ('pending','confirmed','preparing'))
        OR (state IN ('confirmed','preparing') AND ?='pending')
        THEN state ELSE ? END,
      checkpoint=CASE WHEN state IN ('no_answer','deferred') THEN checkpoint
        WHEN (state IN ('shipped','signed','collected','returned','cancelled') AND ? IN ('pending','confirmed','preparing'))
        OR (state IN ('confirmed','preparing') AND ?='pending')
        THEN checkpoint ELSE ? END
      WHERE id=? AND client_id=?`).bind(state,state,state,state,state,checkpoint(state),row.id,connection.client_id).run();await env.DB.prepare('UPDATE store_connections SET last_sync_at=?,last_error=NULL,updated_at=? WHERE id=? AND client_id=?').bind(now(),now(),connection.id,connection.client_id).run();return {ok:true,event:'status-update',id:row.id};
  }
  if(!payload.id||!payload.store_id)return null;
  if(!connection){connection=await env.DB.prepare("SELECT * FROM store_connections WHERE provider='easyorders' AND status='connected' AND external_store_id=? ORDER BY updated_at DESC LIMIT 1").bind(text(payload.store_id)).first();if(!connection)return null;}
  await verifyWebhook(env,connection,sent,{trustedInternalRecovery});await bindExternalStore(env,connection,payload.store_id);return upsertEasyOrder(env,connection,payload,{createOnly});
}
