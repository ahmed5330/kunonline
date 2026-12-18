import assert from 'node:assert/strict';
import {reconcileEasyOrdersOrders,orderSnapshotMatches} from '../src/easyorders-order-reconciliation.js';

// ------------------------------------------------------------ encryption
// readConnectionSecrets always decrypts, so the fixture stores a real
// AES-GCM ciphertext under a throwaway test key.
const b64=bytes=>Buffer.from(bytes).toString('base64');
const testKey=crypto.getRandomValues(new Uint8Array(32));
const cryptoKey=await crypto.subtle.importKey('raw',testKey,{name:'AES-GCM'},false,['encrypt']);
const iv=crypto.getRandomValues(new Uint8Array(12));
const apiKeyCiphertext=b64(new Uint8Array(await crypto.subtle.encrypt({name:'AES-GCM',iv},cryptoKey,new TextEncoder().encode('test-api-key'))));
const ENV_KEY=b64(testKey),ENV_IV=b64(iv);

// ---------------------------------------------------------------- fixtures
const CONNECTION={id:'CONN-1',client_id:'CLIENT-1',provider:'easyorders',status:'connected',external_store_id:'STORE-EXT-1',
  config_json:JSON.stringify({kunStoreId:'STORE-KUN-1',easyOrdersRecoveryHighestShortId:500,easyOrdersRecoveryCursor:501,easyOrdersRecoveryLastStatus:'healthy'})};
const ORDER={id:'EO-ORDER-501',short_id:501,store_id:'STORE-EXT-1',status:'confirmed',full_name:'عميل',phone:'01000000000',government:'أسيوط',address:'شارع',total_cost:300,updated_at:'2026-12-19T00:00:00.000Z',
  cart_items:[{quantity:1,price:300,product:{name:'كريم'},variant:{variation_props:[]}}]};

function fakeDb({connections=[CONNECTION],storedOrder=null,log=[]}={}){
  // Deep copy: mutateEasyOrdersConfig writes the new config back onto the
  // connection object, so a shared fixture would leak between scenarios.
  const db={connections:connections.map(row=>({...row})),storedOrder,log};
  db.prepare=sql=>{
    const stmt={sql,args:[],bind(...args){stmt.args=args;return stmt;},
      async first(){
        db.log.push(sql);
        if(/^SELECT \* FROM store_connections WHERE id=\?/.test(sql))return db.connections.find(c=>c.id===stmt.args[0])||null;
        if(/^SELECT config_json FROM store_connections/.test(sql))return {config_json:(db.connections.find(c=>c.id===stmt.args[0])||{}).config_json||'{}'};
        if(/^SELECT \* FROM store_connections WHERE provider=/.test(sql))return null;
        if(/FROM integration_secrets/.test(sql))return null;
        if(/^SELECT id FROM stores/.test(sql))return {id:'STORE-KUN-1'};
        if(/^SELECT id,state,total,qty/.test(sql))return db.storedOrder;
        if(/^SELECT id,client_id,store_id FROM orders WHERE id=\?/.test(sql))return null;
        if(/^SELECT id FROM customers/.test(sql))return null;
        if(/^SELECT id FROM orders WHERE client_id=\? AND \(id=\? OR ref=\?\)/.test(sql))return db.storedOrder?{id:db.storedOrder.id}:null;
        if(/^SELECT history FROM orders/.test(sql))return {history:'[]'};
        return null;
      },
      async all(){
        db.log.push(sql);
        if(/^SELECT \* FROM store_connections WHERE provider='easyorders'/.test(sql))return {results:db.connections};
        if(/FROM integration_secrets/.test(sql))return {results:[{secret_name:'api_key',ciphertext_b64:apiKeyCiphertext,iv_b64:ENV_IV}]};
        return {results:[]};
      },
      async run(){db.log.push(sql);return {success:true,meta:{changes:1}};}
    };
    return stmt;
  };
  db.writes=()=>db.log.filter(sql=>/^(INSERT|UPDATE)/.test(sql));
  return db;
}

function fetcherFrom(orders,{missingFrom}={}){
  const calls=[];
  const fetcher=async url=>{
    const shortId=Number(String(url).split('/').filter(Boolean).at(-1));
    calls.push(shortId);
    const order=orders.find(o=>Number(o.short_id)===shortId);
    if(order)return new Response(JSON.stringify(order),{status:200,headers:{'Content-Type':'application/json'}});
    return new Response(JSON.stringify({message:'record not found'}),{status:404,headers:{'Content-Type':'application/json'}});
  };
  fetcher.calls=calls;
  return fetcher;
}

// ------------------------------------------------- 1. snapshot comparison
const stored={id:'EO-ORDER-501',state:'confirmed',total:300,qty:1,phone:'01000000000',address:'شارع',name:'عميل',gov:'أسيوط',product:'كريم',product_note:''};
assert.equal(orderSnapshotMatches(stored,ORDER),true,'identical payload must match the stored row');
assert.equal(orderSnapshotMatches(null,ORDER),false,'a missing row is never unchanged');
assert.equal(orderSnapshotMatches({...stored,state:'pending'},ORDER),false,'a status change must re-ingest');
assert.equal(orderSnapshotMatches({...stored,total:250},ORDER),false,'a total change must re-ingest');
assert.equal(orderSnapshotMatches({...stored,address:'عنوان تاني'},ORDER),false,'an address change must re-ingest');
assert.equal(orderSnapshotMatches({...stored,phone:'01111111111'},ORDER),false,'a phone change must re-ingest');

// ------------------------------------------------- 2. idle run: one probe
{
  const db=fakeDb(),fetcher=fetcherFrom([]);
  const result=await reconcileEasyOrdersOrders({DB:db,INTEGRATION_ENCRYPTION_KEY:ENV_KEY,SESSION_SECRET:'test-session-secret'},{maxRequests:30,lookback:80,fetcher});
  assert.equal(result.requests,1,`an idle run must cost exactly one provider request, got ${result.requests}`);
  assert.deepEqual(fetcher.calls,[501],'the idle run probes only the newest Short ID + 1');
  const saved=JSON.parse(db.connections[0].config_json);
  assert.equal(saved.easyOrdersRecoveryIdleStreak,1,'the idle streak advances');
  assert.ok(Date.parse(saved.easyOrdersRecoveryNextProbeAt)>Date.now(),'a next probe time is stored');
  assert.equal(saved.easyOrdersRecoveryCursor,501,'the cursor stays at the newest known Short ID + 1');
  assert.equal(result.status,'healthy');
}

// ------------------------------------------- 3. inside the backoff window
{
  const nextProbeAt=new Date(Date.now()+10*60_000).toISOString();
  const connection={...CONNECTION,config_json:JSON.stringify({...JSON.parse(CONNECTION.config_json),easyOrdersRecoveryIdleStreak:3,easyOrdersRecoveryNextProbeAt:nextProbeAt})};
  const db=fakeDb({connections:[connection]}),fetcher=fetcherFrom([]);
  const result=await reconcileEasyOrdersOrders({DB:db,INTEGRATION_ENCRYPTION_KEY:ENV_KEY,SESSION_SECRET:'test-session-secret'},{maxRequests:30,lookback:80,fetcher});
  assert.equal(result.requests,0,'a run inside the backoff window must not call the provider');
  assert.deepEqual(fetcher.calls,[]);
  assert.equal(result.idleConnections,1);
  assert.equal(JSON.parse(db.connections[0].config_json).easyOrdersRecoveryNextProbeAt,nextProbeAt,'the backoff time is preserved');
}

// ------------------------------- 4. unchanged order: no re-ingest, no write
{
  const db=fakeDb({storedOrder:{...stored}}),fetcher=fetcherFrom([ORDER]);
  const result=await reconcileEasyOrdersOrders({DB:db,INTEGRATION_ENCRYPTION_KEY:ENV_KEY,SESSION_SECRET:'test-session-secret'},{maxRequests:30,lookback:80,fetcher});
  assert.equal(result.requests,3,'a hit plus the burst misses cost three requests');
  assert.equal(result.unchanged,1,'the order is reported as unchanged');
  assert.equal(result.recovered,0);
  assert.equal(db.writes().filter(sql=>/INSERT INTO orders|INSERT INTO customers/.test(sql)).length,0,'an unchanged order must not be written again');
  const saved=JSON.parse(db.connections[0].config_json);
  assert.equal(saved.easyOrdersRecoveryCursor,502,'the cursor advances past the unchanged order');
  assert.equal(saved.easyOrdersRecoveryHighestShortId,501);
  assert.equal(saved.easyOrdersRecoveryIdleStreak,0,'activity clears the idle streak');
  assert.equal(saved.easyOrdersRecoveryNextProbeAt,null);
}

// ------------------------------------- 5. a new order is ingested, then stop
{
  const db=fakeDb(),fetcher=fetcherFrom([ORDER]);
  const result=await reconcileEasyOrdersOrders({DB:db,INTEGRATION_ENCRYPTION_KEY:ENV_KEY,SESSION_SECRET:'test-session-secret'},{maxRequests:30,lookback:80,fetcher});
  assert.equal(result.recovered,1,'a new order is recovered');
  assert.ok(db.log.some(sql=>/INSERT INTO orders/.test(sql)),'the canonical ingest writes the order');
  assert.equal(result.requests,3,'the burst walk stops after the burst miss limit, not after 30 probes');
}

// ---------------------------------- 6. provider failure keeps the cursor put
{
  const db=fakeDb();
  const fetcher=async()=>{throw new Error('provider down');};
  const result=await reconcileEasyOrdersOrders({DB:db,INTEGRATION_ENCRYPTION_KEY:ENV_KEY,SESSION_SECRET:'test-session-secret'},{maxRequests:30,lookback:80,fetcher});
  assert.equal(result.failedConnections,1);
  const saved=JSON.parse(db.connections[0].config_json);
  assert.equal(saved.easyOrdersRecoveryCursor,501,'a failed read must not advance the cursor');
  assert.equal(saved.easyOrdersRecoveryLastStatus,'error');
}

// ------------------------------------------------------- 7. first run seed
{
  const connection={...CONNECTION,config_json:JSON.stringify({kunStoreId:'STORE-KUN-1',webhookLastShortId:900,webhookLastOrderId:'EO-900'})};
  const db=fakeDb({connections:[connection]}),fetcher=fetcherFrom([]);
  const result=await reconcileEasyOrdersOrders({DB:db,INTEGRATION_ENCRYPTION_KEY:ENV_KEY,SESSION_SECRET:'test-session-secret'},{maxRequests:30,lookback:80,fetcher});
  const saved=JSON.parse(db.connections[0].config_json);
  assert.equal(saved.easyOrdersRecoveryHighestShortId,900,'the first run seeds from the last webhook Short ID');
  assert.equal(result.requests,30,'the first run spends the whole budget walking the seeded window');
  assert.equal(saved.easyOrdersRecoveryCursor,850,'the seeded 80-Short-ID window is walked 30 ids per run');
  assert.equal(saved.easyOrdersRecoveryHighestShortId-850+1,51,'51 Short IDs stay queued for the next runs');
  assert.equal(saved.easyOrdersRecoveryLastStatus,'catching_up');
}

console.log('Easy Orders incremental sync passed: idle runs cost one probe, backoff is honoured, unchanged orders are skipped, new orders are ingested, failures never advance the cursor, and the first run seeds from the last webhook.');
