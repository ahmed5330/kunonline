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
const minutesAgo=n=>new Date(Date.now()-n*60_000).toISOString();
const CONNECTION={id:'CONN-1',client_id:'CLIENT-1',provider:'easyorders',status:'connected',external_store_id:'STORE-EXT-1',
  config_json:JSON.stringify({kunStoreId:'STORE-KUN-1',easyOrdersRecoveryHighestShortId:500,easyOrdersRecoveryCursor:501,easyOrdersRecoveryLastStatus:'healthy',webhookLastReceivedAt:minutesAgo(10)})};
const connectionWith=(patch)=>({...CONNECTION,config_json:JSON.stringify({...JSON.parse(CONNECTION.config_json),...patch})});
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

// ------------------------------------ 2. idle run: bounded lookahead probes
{
  const db=fakeDb(),fetcher=fetcherFrom([]);
  const result=await reconcileEasyOrdersOrders({DB:db,INTEGRATION_ENCRYPTION_KEY:ENV_KEY,SESSION_SECRET:'test-session-secret'},{maxRequests:30,lookback:80,fetcher});
  assert.equal(result.requests,6,`an idle run costs the bounded lookahead (6 probes), got ${result.requests}`);
  assert.deepEqual(fetcher.calls,[501,502,504,508,516,530],'the lookahead widens geometrically from highest+1');
  const saved=JSON.parse(db.connections[0].config_json);
  assert.equal(saved.easyOrdersRecoveryIdleStreak,1,'the idle streak advances');
  assert.ok(Date.parse(saved.easyOrdersRecoveryNextProbeAt)>Date.now(),'a next probe time is stored while webhooks are healthy');
  assert.equal(saved.easyOrdersRecoveryCursor,501,'the cursor stays at the newest known Short ID + 1');
  assert.equal(result.status,'healthy');
}

// ------------------ 2b. no webhook ever delivered: sweep every single tick
{
  const connection=connectionWith({webhookLastReceivedAt:null});
  const db=fakeDb({connections:[connection]}),fetcher=fetcherFrom([]);
  const result=await reconcileEasyOrdersOrders({DB:db,INTEGRATION_ENCRYPTION_KEY:ENV_KEY,SESSION_SECRET:'test-session-secret'},{maxRequests:30,lookback:80,fetcher});
  assert.equal(result.requests,6,'the scan still sweeps every tick when no webhook has ever arrived');
  const saved=JSON.parse(db.connections[0].config_json);
  assert.equal(saved.easyOrdersRecoveryNextProbeAt,null,'no backoff is stored while the webhook path is unproven');
}

// ------------------------- 3. inside the backoff: cheap probe, no sweep
{
  const nextProbeAt=new Date(Date.now()+10*60_000).toISOString();
  const connection=connectionWith({easyOrdersRecoveryIdleStreak:3,easyOrdersRecoveryNextProbeAt:nextProbeAt,webhookLastReceivedAt:minutesAgo(15)});
  const db=fakeDb({connections:[connection]}),fetcher=fetcherFrom([]);
  const result=await reconcileEasyOrdersOrders({DB:db,INTEGRATION_ENCRYPTION_KEY:ENV_KEY,SESSION_SECRET:'test-session-secret'},{maxRequests:30,lookback:80,fetcher});
  assert.deepEqual(fetcher.calls,[501],'inside the backoff only the immediate successor is probed');
  assert.equal(result.idleConnections,1);
  assert.equal(JSON.parse(db.connections[0].config_json).easyOrdersRecoveryNextProbeAt,nextProbeAt,'the sweep time is preserved');
}

// -------------------- 3b. a hole inside the backoff waits for the sweep
{
  const nextProbeAt=new Date(Date.now()+10*60_000).toISOString();
  const connection=connectionWith({easyOrdersRecoveryIdleStreak:3,easyOrdersRecoveryNextProbeAt:nextProbeAt,webhookLastReceivedAt:minutesAgo(15)});
  const db=fakeDb({connections:[connection]}),fetcher=fetcherFrom([{...ORDER,id:'EO-502',short_id:502}]);
  const result=await reconcileEasyOrdersOrders({DB:db,INTEGRATION_ENCRYPTION_KEY:ENV_KEY,SESSION_SECRET:'test-session-secret'},{maxRequests:30,lookback:80,fetcher});
  assert.deepEqual(fetcher.calls,[501],'a hole behind 501 is not swept until the backoff expires');
  assert.equal(result.recovered,0);
  const after=JSON.parse(db.connections[0].config_json);
  assert.equal(after.easyOrdersRecoveryHighestShortId,500,'the ceiling is unchanged while the sweep is deferred');
}

// ------------------------------- 4. unchanged order: no re-ingest, no write
{
  const db=fakeDb({storedOrder:{...stored}}),fetcher=fetcherFrom([ORDER]);
  const result=await reconcileEasyOrdersOrders({DB:db,INTEGRATION_ENCRYPTION_KEY:ENV_KEY,SESSION_SECRET:'test-session-secret'},{maxRequests:30,lookback:80,fetcher});
  assert.equal(result.requests,3,'a hit at highest+1 plus the two burst misses cost three requests');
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

// ---------------- 8. N+1 missing, N+2 exists, its webhook never arrived
{
  const order502={...ORDER,id:'EO-ORDER-502',short_id:502};
  const db=fakeDb(),fetcher=fetcherFrom([order502]);
  const first=await reconcileEasyOrdersOrders({DB:db,INTEGRATION_ENCRYPTION_KEY:ENV_KEY,SESSION_SECRET:'test-session-secret'},{maxRequests:30,lookback:80,fetcher});
  const saved=JSON.parse(db.connections[0].config_json);
  assert.deepEqual(fetcher.calls.slice(0,2),[501,502],'the lookahead skips the hole at 501 and reaches 502');
  assert.equal(saved.easyOrdersRecoveryHighestShortId,502,'the order behind the hole raises the ceiling in the same run');
  assert.equal(first.recovered,1,'the order behind the hole is ingested in the same run');
  assert.equal(saved.easyOrdersRecoveryCursor,501,'the cursor is not moved over the unread hole');
  assert.equal(saved.easyOrdersRecoveryLastStatus,'catching_up','the unread hole keeps the connection catching up');
  assert.ok(Date.parse(saved.easyOrdersRecoveryNextProbeAt||'1970-01-01')<=Date.now()+1000,'no backoff is stored while a gap is open');

  // The next run walks the hole, re-reads 502 without writing it again and
  // closes the gap. The fake DB is stateless, so stand in for the row the
  // first run wrote.
  db.storedOrder={...stored,id:'EO-ORDER-502'};
  const second=await reconcileEasyOrdersOrders({DB:db,INTEGRATION_ENCRYPTION_KEY:ENV_KEY,SESSION_SECRET:'test-session-secret'},{maxRequests:30,lookback:80,fetcher});
  const after=JSON.parse(db.connections[0].config_json);
  assert.equal(second.recovered,0,'the second run recovers nothing new');
  assert.ok(second.unchanged>=1,'the second run sees 502 as already stored');
  assert.equal(after.easyOrdersRecoveryCursor,503,'the cursor passes the hole and 502');
  assert.equal(after.easyOrdersRecoveryHighestShortId,502);
}

// ------------------------ 9. the webhook clears the idle backoff (v34 wiring)
{
  const source=await (await import('node:fs/promises')).readFile(new URL('../src/index-commerce-v34.js',import.meta.url),'utf8');
  assert.match(source,/easyOrdersRecoveryIdleStreak:0/,'a delivered webhook resets the idle streak');
  assert.match(source,/easyOrdersRecoveryNextProbeAt:null/,'a delivered webhook clears the next probe time');
}

console.log('Easy Orders incremental sync passed: idle runs cost the bounded lookahead, backoff is honoured only while webhooks are healthy, a hole at N+1 still reaches N+2 in the same run, unchanged orders are skipped, new orders are ingested, failures never advance the cursor, and the first run seeds from the last webhook.');
