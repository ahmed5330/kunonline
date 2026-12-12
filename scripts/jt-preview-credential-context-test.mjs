// Offline only: two synthetic keys, an in-memory SQLite D1 adapter, no network.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {DatabaseSync} from 'node:sqlite';
import {encryptSecret,decryptSecret} from '../src/integration-secrets.js';
import {handleJtPrintWorkflowV2} from '../src/jt-print-workflow-v2.js';
import {dispatchPreviewJtShipment,runPreviewJtShipment,isJtShipmentPost} from '../src/jt-preview-shipment.js';

const sql=new DatabaseSync(':memory:');
sql.exec(`
  CREATE TABLE orders (id TEXT PRIMARY KEY,client_id TEXT,store_id TEXT,state TEXT,history TEXT,awb TEXT,ref TEXT,name TEXT,phone TEXT,gov TEXT,address TEXT,product TEXT,qty INTEGER,total REAL);
  CREATE TABLE stores (id TEXT,client_id TEXT,name TEXT,code TEXT,is_default INTEGER,status TEXT);
  CREATE TABLE user_store_access (user_id TEXT,client_id TEXT,store_id TEXT,role TEXT);
  CREATE TABLE inventory_shipments (client_id TEXT,order_id TEXT,status TEXT);
  CREATE TABLE store_connections (id TEXT,client_id TEXT,provider TEXT,status TEXT,updated_at TEXT,created_at TEXT);
  CREATE TABLE integration_secrets (client_id TEXT,connection_id TEXT,secret_name TEXT,ciphertext_b64 TEXT,iv_b64 TEXT);
  CREATE TABLE order_events (id TEXT,client_id TEXT,store_id TEXT,order_id TEXT,event_type TEXT,actor_user_id TEXT,actor_email TEXT,source TEXT,metadata_json TEXT,created_at TEXT);
  CREATE TABLE wallet_accounts (client_id TEXT,balance REAL,status TEXT,currency TEXT,base_order_fee REAL,billing_version TEXT);
  CREATE TABLE subscriptions (id TEXT,client_id TEXT,status TEXT,amount REAL,created_at TEXT);
  INSERT INTO stores VALUES ('store-a','tenant-a','Fixture store','A',1,'active');
  INSERT INTO orders VALUES ('order-a','tenant-a','store-a','confirmed','[]',NULL,'REF-A','Fixture recipient','01000000000','Cairo','Fixture street','Fixture goods',1,150);
  INSERT INTO store_connections VALUES ('conn-a','tenant-a','jt','configured','2026-01-01','2026-01-01');
  INSERT INTO wallet_accounts VALUES ('tenant-a',100,'active','EGP',2,'v27');
  INSERT INTO subscriptions VALUES ('sub-a','tenant-a','paused',0,'2026-01-01');
`);
const db={prepare(statement){return {bind(...params){return {
  async first(){return sql.prepare(statement).get(...params)||null;},
  async all(){return {results:sql.prepare(statement).all(...params)};},
  async run(){return {meta:{changes:Number(sql.prepare(statement).run(...params).changes)}};}
};}};}};
const readOrder=()=>sql.prepare("SELECT * FROM orders WHERE id='order-a'").get();
const preview={APP_ENV:'preview',SESSION_SECRET:'synthetic-preview-session-only',DB:db};
const productionKey=Buffer.alloc(32,0x53).toString('base64');
const mixed={APP_ENV:'production',INTEGRATION_ENCRYPTION_KEY:productionKey,DB:db};
const secrets={api_account:'fixture-account',private_key:'fixture-private!',source_code:'fixture-source',customer_code:'fixture-customer',customer_password:'fixture-password',sender_name:'Fixture sender',sender_mobile:'01000000001',sender_prov:'Cairo',sender_city:'Cairo',sender_area:'Fixture area',sender_street:'Fixture sender street'};
for(const [name,value] of Object.entries(secrets)){
  const sealed=await encryptSecret(preview,value);
  sql.prepare('INSERT INTO integration_secrets VALUES (?,?,?,?,?)').run('tenant-a','conn-a',name,sealed.ciphertextB64,sealed.ivB64);
}
const sealed=await encryptSecret(preview,'1234567890123456');
assert.equal(Buffer.from(sealed.ciphertextB64,'base64').length,32);
assert.equal(Buffer.from(sealed.ivB64,'base64').length,12);
await assert.rejects(()=>decryptSecret(mixed,sealed.ciphertextB64,sealed.ivB64),e=>e.name==='OperationError');
assert.equal(await decryptSecret(preview,sealed.ciphertextB64,sealed.ivB64),'1234567890123456');

let carrierCalls=0,publicCalls=0,prodDbCalls=0,rpcCalls=0,identityCalls=0;
const oldFetch=globalThis.fetch;
globalThis.fetch=async()=>{carrierCalls++;throw new Error('Network is forbidden in this test');};
const admin={role:'admin',uid:'fixture-admin'};
let me=admin;
const delegate={async fetch(request,env){
  identityCalls++;
  assert.equal(env,preview);
  assert.equal(request.method,'GET');
  assert.equal(new URL(request.url).pathname,'/api/me');
  assert.equal(request.headers.get('Authorization'),'Bearer fixture-session');
  return Response.json(me||{}, {status:me?200:401});
}};
const request=(suffix='',method='POST',body={clientId:'tenant-a',storeId:'store-a',city:'Cairo',area:'Fixture area',street:'Fixture delivery street'})=>new Request('https://app.example.invalid/api/jt/shipments/order-a'+suffix,{method,headers:{Authorization:'Bearer fixture-session','Content-Type':'application/json'},...(method==='POST'?{body:JSON.stringify(body)}:{})});
const prod={APP_ENV:'production',INTEGRATION_ENCRYPTION_KEY:productionKey,DB:{prepare(){prodDbCalls++;throw Error('Production DB forbidden');}},PREVIEW_DB:db,
  PREVIEW_APP:{async fetch(){publicCalls++;throw Error('Public Preview forbidden');}},
  PREVIEW_JT_SHIPMENTS:{async runShipment(req){rpcCalls++;return runPreviewJtShipment({request:req,env:preview,delegate});}}
};
try{
  // Reproduce old Production-with-Preview-DB failure in the actual handler.
  await assert.rejects(()=>handleJtPrintWorkflowV2({request:request(),env:mixed,me:admin}),e=>e.name==='OperationError');
  assert.equal(readOrder().history,'[]');
  assert.equal(carrierCalls,0);
  // Missing/failed RPC is terminal, even with Preview HTTP and D1 available.
  const absent=await dispatchPreviewJtShipment(request(),{...prod,PREVIEW_JT_SHIPMENTS:undefined});
  assert.equal(absent.status,503);
  assert.equal((await absent.json()).code,'JT_PREVIEW_SHIPMENT_UNAVAILABLE');
  let failures=0;
  const broken=await dispatchPreviewJtShipment(request(),{...prod,PREVIEW_JT_SHIPMENTS:{async runShipment(){failures++;throw Error('simulated RPC outage');}}});
  assert.equal(broken.status,503);assert.equal(failures,1);
  assert.equal(readOrder().history,'[]');
  // The private endpoint validates method, environment, identity, store and billing.
  assert.equal((await runPreviewJtShipment({request:request('','GET'),env:preview,delegate})).status,404);
  assert.equal((await runPreviewJtShipment({request:request(),env:mixed,delegate})).status,503);
  me=null;
  assert.equal((await dispatchPreviewJtShipment(request(),prod)).status,401);
  me={role:'ops',uid:'fixture-no-grant'};
  assert.equal((await dispatchPreviewJtShipment(request(),prod)).status,403);
  me={role:'client',uid:'fixture-client',clientId:'tenant-a'};
  assert.equal((await dispatchPreviewJtShipment(request(),prod)).status,402);
  me=admin;
  assert.equal((await dispatchPreviewJtShipment(request('','POST',{clientId:'tenant-a',storeId:'wrong-store'}),prod)).status,409);
  assert.equal(readOrder().history,'[]');
  // Success using actual handler + actual decrypt + actual SQL against Preview DB.
  const before=rpcCalls;
  const result=await dispatchPreviewJtShipment(request(),prod);
  assert.equal(result.status,201);
  const payload=await result.json();
  assert.equal(payload.queuedForPrint,true);assert.equal(payload.shipmentCreated,false);
  assert.equal(rpcCalls,before+1);
  const row=readOrder(),history=JSON.parse(row.history);
  assert.equal(row.state,'confirmed');assert.equal(row.awb,null);
  assert.equal(history.length,1);assert.equal(history[0].type,'jt_print_queued');
  assert.equal(history[0].externalCreated,false);
  assert.equal(history[0].sourceCode,secrets.source_code);
  assert.equal(history[0].shipment.senderName,secrets.sender_name);
  assert.equal(history[0].shipment.street,'Fixture delivery street');
  assert.equal(sql.prepare('SELECT count(*) n FROM order_events').get().n,1);
  // Lost response after successful dispatch: fail closed, no retry or fallback.
  let lostCalls=0;
  const lost=await dispatchPreviewJtShipment(request(),{...prod,PREVIEW_JT_SHIPMENTS:{async runShipment(req){
    lostCalls++;await runPreviewJtShipment({request:req,env:preview,delegate});throw Error('simulated lost reply');
  }}});
  assert.equal(lost.status,503);assert.equal(lostCalls,1);
  const again=await dispatchPreviewJtShipment(request(),prod);
  assert.equal((await again.json()).idempotent,true);
  assert.equal(readOrder().history,row.history);
  // All three actions are routed through the named service, not the default HTTP handler.
  for(const suffix of ['', '/print','/void']){
    let count=0;
    const req=request(suffix);
    assert.equal(isJtShipmentPost(req),true);
    const out=await dispatchPreviewJtShipment(req,{...prod,PREVIEW_JT_SHIPMENTS:{async runShipment(incoming){count++;assert.equal(incoming,req);return Response.json({fixture:true},{status:409});}}});
    assert.equal(out.status,409);assert.equal(count,1);
  }
  assert.equal(await dispatchPreviewJtShipment(request('/other'),prod),null);
  assert.equal(carrierCalls,0);assert.equal(publicCalls,0);assert.equal(prodDbCalls,0);
  assert.ok(identityCalls>0);
}finally{globalThis.fetch=oldFetch;sql.close();}

const read=p=>readFileSync(new URL('../'+p,import.meta.url),'utf8');
const production=read('src/index-production-mobile-update.js'),previewEntry=read('src/index-commerce-v38.js'),config=read('wrangler.production.toml');
assert.match(config,/\[\[services\]\]\s*binding = "PREVIEW_JT_SHIPMENTS"\s*service = "kunonline-preview"\s*entrypoint = "JtShipmentEntrypoint"/);
assert.match(previewEntry,/export class JtShipmentEntrypoint extends WorkerEntrypoint/);
assert.match(previewEntry,/runPreviewJtShipment\(\{request,env:this\.env,ctx:this\.ctx,delegate:app\}\)/);
assert.match(production,/if\(isJtShipmentPost\(request\)\)return dispatchPreviewJtShipment\(request,env\)/);
assert.ok(production.indexOf('const subscription=await handleSubscriptionControl')<production.indexOf('if(isJtShipmentPost(request))'));
assert.ok(production.indexOf('if(isJtShipmentPost(request))')<production.indexOf('if(shouldUsePreviewBackend(request))'));
assert.doesNotMatch(production,/handleJtPrintWorkflowV2\(/);
console.log('PASS: wrong AES-GCM key rejects; Preview queues with its own DB/key; auth, store, billing, one dispatch, no fallback; zero carrier/public Preview/Production DB calls.');
