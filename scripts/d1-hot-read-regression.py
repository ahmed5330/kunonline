"""Synthetic D1 query equivalence and SQLite VM work regression; no remote DB."""
import sqlite3
import datetime
from pathlib import Path

db=sqlite3.connect(':memory:')
db.executescript("""
CREATE TABLE orders(id TEXT PRIMARY KEY,client_id TEXT NOT NULL,store_id TEXT,date TEXT NOT NULL,created_at TEXT,state TEXT);
CREATE TABLE wallet_accounts(client_id TEXT PRIMARY KEY,balance REAL NOT NULL,billing_version TEXT NOT NULL,billing_start_rowid INTEGER,status TEXT NOT NULL);
CREATE TABLE order_billing(order_id TEXT PRIMARY KEY,client_id TEXT NOT NULL,status TEXT);
CREATE TABLE order_duplicate_links(duplicate_order_id TEXT PRIMARY KEY,canonical_order_id TEXT NOT NULL,client_id TEXT NOT NULL);
CREATE TABLE wallet_log(id TEXT PRIMARY KEY,client_id TEXT NOT NULL,type TEXT NOT NULL,created_at TEXT);
CREATE INDEX idx_orders_client ON orders(client_id,date);
CREATE INDEX idx_orders_client_store_date ON orders(client_id,store_id,date);
CREATE INDEX idx_orders_client_store_state_date ON orders(client_id,store_id,state,date);
CREATE INDEX idx_wallet_client ON wallet_log(client_id,created_at);
CREATE INDEX idx_wallet_log_client_type_created_at ON wallet_log(client_id,type,created_at);
CREATE INDEX idx_order_billing_client_status ON order_billing(client_id,status);
CREATE INDEX idx_dup_links_canonical ON order_duplicate_links(canonical_order_id);
""")
def dated(n): return (datetime.datetime(2026,10,1)+datetime.timedelta(minutes=n)).isoformat()
for c in range(30):
    cl=f'c{c}'
    db.execute('INSERT INTO wallet_accounts VALUES (?,?,?,?,?)',(cl,100,'v27',c*1000+1,'active'))
    for i in range(1000):
        oid=f'{cl}-{i:04d}'; dt=dated(i*30+c)
        db.execute('INSERT INTO orders VALUES (?,?,?,?,?,?)',(oid,cl,'s'+str(i%3),dt,dt,'pending'))
        if i%100 not in (90,91,92,93,94): db.execute('INSERT INTO order_billing VALUES (?,?,?)',(oid,cl,'charged' if i%2 else 'failed'))
        if i%100==93: db.execute('INSERT INTO order_duplicate_links VALUES (?,?,?)',(oid,oid+'x',cl))
    for i in range(300): db.execute('INSERT INTO wallet_log VALUES (?,?,?,?)',(f'{cl}-{i}',cl,'topup' if i%20==0 else 'deduct',dated(i*90+c)))
for cl,bal,ver,status in [('edge',10,'v27','active'),('legacy',10,'legacy','active'),('zero',0,'v27','active'),('inactive',10,'v27','inactive')]:
    db.execute('INSERT INTO wallet_accounts VALUES (?,?,?,?,?)',(cl,bal,ver,None,status))
def order(id,c,store,d,created):
    db.execute('INSERT INTO orders VALUES (?,?,?,?,?,?)',(id,c,store,d,created,'pending'))
for id,d,created in [('edge-old','2026-10-01','2026-10-01T08:59:59Z'),('edge-equal','2026-10-01','2026-10-01T09:00:00Z'),('edge-new','2026-10-02','2026-10-01T09:00:01Z'),('edge-null','2026-10-03',None),('edge-bad','not-a-date','bad'),('edge-dup','2026-10-04','2026-10-04'),('edge-billed','2026-10-05','2026-10-05')]:
    order(id,'edge','s0',d,created)
db.execute("INSERT INTO wallet_log VALUES ('edge-t','edge','topup','2026-10-01T11:00:00+02:00')")
db.execute("INSERT INTO wallet_log VALUES ('edge-invalid','edge','topup','invalid')")
db.execute("INSERT INTO wallet_log VALUES ('edge-other-type','edge','deduct','2099-10-01')")
db.execute("INSERT INTO order_duplicate_links VALUES ('edge-dup','edge-new','edge')")
db.execute("INSERT INTO order_billing VALUES ('edge-billed','edge','failed')")
for cl in ('legacy','zero','inactive'): order(cl+'-o',cl,'s0','2026-10-06','2026-10-06')
order('edge-tie-a','edge','s1','2026-10-07','2026-10-07T00:00:00Z')
order('edge-tie-b','edge','s1','2026-10-07','2026-10-07T00:00:00Z')
order('edge-future','edge','s1','2026-10-08','2026-10-08T00:00:00Z')
order('edge-other','edge','s2','2026-10-07','2026-10-07T00:00:00Z')
q1="""SELECT o.id FROM orders o JOIN wallet_accounts w ON w.client_id=o.client_id AND w.billing_version='v27' AND w.status='active' AND w.balance>0 LEFT JOIN order_billing b ON b.order_id=o.id WHERE o.rowid>COALESCE(w.billing_start_rowid,0) AND b.order_id IS NULL AND NOT EXISTS (SELECT 1 FROM order_duplicate_links dup WHERE dup.duplicate_order_id=o.id) AND NOT EXISTS (SELECT 1 FROM wallet_log t WHERE t.client_id=o.client_id AND t.type='topup' AND datetime(t.created_at)>=datetime(COALESCE(o.created_at,o.date))) ORDER BY COALESCE(o.created_at,o.date) ASC LIMIT ?"""
def optimize(q): return q.replace(' LEFT JOIN order_billing b ON b.order_id=o.id','').replace('b.order_id IS NULL','NOT EXISTS (SELECT 1 FROM order_billing b WHERE b.order_id=o.id)')
q1_main=q1.replace('ORDER BY COALESCE(o.created_at,o.date)','ORDER BY COALESCE(o.date,o.created_at)')
q2="""SELECT id FROM orders o WHERE ((o.client_id=? AND o.store_id=?)) AND (o.created_at > ? OR (o.created_at = ? AND o.id > ?)) AND o.created_at <= ? ORDER BY o.created_at ASC,o.id ASC LIMIT ?"""
q2_range=q2.replace('AND (o.created_at > ?', 'AND o.created_at >= ? AND (o.created_at > ?')
p2=('c0','s0',dated(900*30),dated(900*30),'c0-0900',dated(960*30),20)
p2_range=(*p2[:2],p2[2],*p2[2:])
p_edge=('edge','s1','2026-10-07T00:00:00Z','2026-10-07T00:00:00Z','edge-tie-a','2026-10-08T00:00:00Z',20)
p_edge_range=(*p_edge[:2],p_edge[2],*p_edge[2:])
def measure(sql,params):
    plan=[r[3] for r in db.execute('EXPLAIN QUERY PLAN '+sql,params)]
    n=[0]
    def cb(): n[0]+=1;return 0
    db.set_progress_handler(cb,100)
    try: out=db.execute(sql,params).fetchall()
    finally: db.set_progress_handler(None,0)
    return out,n[0]*100,plan
baseline=[measure(q,(100,)) for q in (q1,q1_main)]
edge_pred=q1.replace('ORDER BY', "AND o.client_id IN ('edge','legacy','zero','inactive') ORDER BY")
edge_before=measure(edge_pred,(100,))[0]
assert {'edge-new','edge-null','edge-bad','edge-tie-a','edge-tie-b','edge-future','edge-other'} == {r[0] for r in edge_before}
base_cursor=measure(q2,p2); edge_cursor=measure(q2,p_edge)
assert edge_cursor[0]==[('edge-tie-b',),('edge-future',)]
migration=Path('migrations/0101_d1_hot_read_indexes.sql').read_text()
db.executescript(migration)
db.executescript(migration) # idempotence
for q,b in zip((optimize(q1),optimize(q1_main)),baseline):
    after=measure(q,(100,)); assert after[0]==b[0]
    assert after[1]<b[1]*0.5,(b[1],after[1],after[2]); print('wallet query VM steps before/after',b[1],after[1],after[2])
assert set(measure(optimize(edge_pred),(100,))[0])==set(edge_before)
db.execute("INSERT INTO order_billing VALUES(NULL,'edge','failed')")
assert set(measure(optimize(edge_pred),(100,))[0])==set(edge_before)
assert set(measure(edge_pred,(100,))[0])==set(edge_before)
index_only=measure(q2,p2); assert index_only[0]==base_cursor[0]; print('cursor index only',base_cursor[1],index_only[1],index_only[2])
after_cursor=measure(q2_range,p2_range); assert after_cursor[0]==base_cursor[0]
assert measure(q2_range,p_edge_range)[0]==edge_cursor[0]
assert after_cursor[1]<base_cursor[1]*0.5,(base_cursor[1],after_cursor[1],after_cursor[2]);print('cursor VM steps before/after',base_cursor[1],after_cursor[1],after_cursor[2])
for original in (q1,q1_main):
    for lim in (1,2,100,30000):
        scoped=original.replace('ORDER BY',' AND o.client_id= ? ORDER BY')
        a=measure(scoped,('edge',lim))[0];b=measure(optimize(scoped),('edge',lim))[0]
        # ORDER BY timestamp ties are unspecified by both versions.
        assert len(a)==len(b) and set(a)==set(b)

# Multiple authorized store pairs retain tenant isolation and cursor ordering.
multi=q2.replace('((o.client_id=? AND o.store_id=?))','((o.client_id=? AND o.store_id=?) OR (o.client_id=? AND o.store_id=?))')
multi_range=multi.replace('AND (o.created_at > ?', 'AND o.created_at >= ? AND (o.created_at > ?')
mp=('edge','s1','edge','s2',*p_edge[2:])
mpr=(*mp[:4],mp[4],*mp[4:])
assert measure(multi,mp)[0]==measure(multi_range,mpr)[0]
assert measure(multi_range,mpr)[0]==[('edge-tie-b',),('edge-future',)]
mp2=('edge','s1','edge','s2','2026-10-07T00:00:00Z','2026-10-07T00:00:00Z','','2026-10-08T00:00:00Z',20)
mpr2=(*mp2[:4],mp2[4],*mp2[4:])
assert measure(multi_range,mpr2)[0]==[('edge-other',),('edge-tie-a',),('edge-tie-b',),('edge-future',)]

# Source checks anchor the synthetic tests to the actual path.
wallet=Path('src/wallet-orders.js').read_text().split('export async function reconcileUnbilledOrders',1)[1]
assert 'NOT EXISTS (SELECT 1 FROM order_billing b WHERE b.order_id=o.id)' in wallet
assert 'LEFT JOIN order_billing' not in wallet
assert 'datetime(t.created_at)>=datetime(COALESCE(o.created_at,o.date))' in wallet
assert 'AND NOT EXISTS (SELECT 1 FROM order_duplicate_links' in wallet
assert 'o.rowid>COALESCE(w.billing_start_rowid,0)' in wallet
assert "w.billing_version='v27' AND w.status='active' AND w.balance>0" in wallet
if Path('src/mobile-order-alerts.js').exists():
    cursor=Path('src/mobile-order-alerts.js').read_text()
    assert 'AND o.created_at >= ?' in cursor
    assert '...bindings,after,after,after,afterId,until' in cursor
    assert "chunk.map(()=>'(o.client_id=? AND o.store_id=?)')" in cursor
print('PASS (synthetic SQLite VM operations; not billable D1 rows)')
