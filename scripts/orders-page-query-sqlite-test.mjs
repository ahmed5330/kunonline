/* اختبار بناء استعلام صفحة الأوردرات على SQLite حقيقي:
   التبويبات، البحث، فلتر المصدر، مدى التاريخ، الفرز، الترقيم، والعدّادات. */
import { DatabaseSync } from 'node:sqlite';
import assert from 'node:assert/strict';
import { buildOrdersPageQuery, ORDERS_PAGE_TAB_STATES } from '../src/orders-page-query.js';

const db = new DatabaseSync(':memory:');
db.exec(`CREATE TABLE orders (
  id TEXT PRIMARY KEY, client_id TEXT, store_id TEXT, ref TEXT, date TEXT, name TEXT, phone TEXT,
  awb TEXT, product TEXT, state TEXT, source TEXT, total REAL, created_at TEXT, history TEXT DEFAULT '[]'
);`);

const states = ['pending', 'no_answer', 'confirmed', 'preparing', 'shipped', 'signed', 'collected', 'returned', 'cancelled', 'deferred'];
const insert = db.prepare('INSERT INTO orders (id,client_id,store_id,ref,date,name,phone,awb,product,state,source,total,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)');
const day = n => `2026-12-${String(n).padStart(2, '0')}`;
let seq = 0;
for (let d = 1; d <= 12; d += 1) {
  for (let k = 0; k < 10; k += 1) {
    seq += 1;
    const state = states[(d + k) % states.length];
    insert.run(
      `ord-${String(seq).padStart(4, '0')}`, 'client-a', k % 2 ? 'store-1' : 'store-2', `ref-${seq}`,
      day(d), k % 3 === 0 ? `عميل ${seq}` : 'اسم آخر', `0100000${String(seq).padStart(4, '0')}`,
      `AWB${seq}`, 'منتج تجريبي', state, k % 2 ? 'web' : 'chat', 100 + seq, `${day(d)}T09:00:00Z`
    );
  }
}
insert.run('ord-other', 'client-b', 'store-9', 'r-x', day(5), 'عميل تاني', '0111', 'AWBX', 'x', 'pending', 'web', 50, `${day(5)}T09:00:00Z`);

const run = params => {
  const plan = buildOrdersPageQuery(params);
  const total = db.prepare(plan.totalSql).all(...plan.totalBinds)[0].total;
  const rows = db.prepare(plan.pageSql).all(...plan.pageBinds);
  const counts = Object.fromEntries(db.prepare(plan.countsSql).all(...plan.countsBinds).map(r => [r.state, r.c]));
  return { plan, total, rows, counts };
};

// tenant scoping always applies
const scoped = { clientId: 'client-a' };

// 1) needs-action tab = new + no answer, oldest first
const needs = run({ ...scoped, tab: 'needs_action', sort: 'age', dir: 'asc', limit: 500 });
assert.equal(needs.total, needs.rows.length, 'total must match the filtered row count');
assert.ok(needs.rows.every(r => ORDERS_PAGE_TAB_STATES.needs_action.includes(r.state)), 'needs-action tab only returns new + no answer');
assert.equal(needs.rows[0].date <= needs.rows[needs.rows.length - 1].date, true, 'oldest first by default');
assert.equal(needs.counts.pending + needs.counts.no_answer, needs.total, 'tab count equals the filtered total');
assert.equal(Object.keys(needs.counts).length > 2, true, 'counts still report every state for the badges');
assert.equal(needs.rows.some(r => r.client_id === 'client-b'), false, 'other tenants never leak into the page');

// 2) pagination: pages are disjoint and the total is stable
const p1 = run({ ...scoped, tab: 'all', sort: 'age', dir: 'asc', limit: 10, offset: 0 });
const p2 = run({ ...scoped, tab: 'all', sort: 'age', dir: 'asc', limit: 10, offset: 10 });
assert.equal(p1.total, 120, 'all tab total for the tenant');
assert.equal(p1.rows.length, 10);
assert.equal(p2.rows.length, 10);
assert.equal(p1.rows.filter(r => p2.rows.some(x => x.id === r.id)).length, 0, 'page 2 must not repeat page 1');
assert.equal(p1.total, p2.total, 'total does not change with offset');
const tail = run({ ...scoped, tab: 'all', limit: 10, offset: 115 });
assert.equal(tail.rows.length, 5, 'last page is partial');

// 3) search across id / name / phone / awb / product
const byName = run({ ...scoped, tab: 'all', q: 'عميل 7', limit: 200 });
assert.equal(byName.rows.length > 0, true, 'search matches the customer name');
assert.ok(byName.rows.every(r => [r.id, r.ref, r.name, r.phone, r.awb, r.product].some(v => String(v || '').includes('عميل 7'))));
const byId = run({ ...scoped, tab: 'all', q: 'ord-0007', limit: 200 });
assert.equal(byId.rows.length, 1, 'search matches the order id');
assert.equal(byId.total, 1, 'search total is the filtered count, not the table count');

// 4) source filter
const web = run({ ...scoped, tab: 'all', source: 'web', limit: 200 });
assert.ok(web.rows.every(r => r.source === 'web'));
assert.equal(web.total, web.rows.length);

// 5) date range filter
const range = run({ ...scoped, tab: 'all', from: day(3), to: day(5), limit: 200 });
assert.equal(range.total, 30, 'three days of ten orders');
assert.ok(range.rows.every(r => r.date >= day(3) && r.date <= day(5)));

// 6) sorting by total, both directions
const desc = run({ ...scoped, tab: 'all', sort: 'total', dir: 'desc', limit: 5 });
assert.deepEqual(desc.rows.map(r => r.total), [...desc.rows.map(r => r.total)].sort((a, b) => b - a));
const asc = run({ ...scoped, tab: 'all', sort: 'total', dir: 'asc', limit: 5 });
assert.deepEqual(asc.rows.map(r => r.total), [...asc.rows.map(r => r.total)].sort((a, b) => a - b));

// 7) state sort follows the workflow order
const byState = run({ ...scoped, tab: 'all', sort: 'state', dir: 'asc', limit: 200 });
assert.equal(byState.rows[0].state, 'pending', 'workflow order starts at new');

// 8) store scoping and clamping
const store1 = run({ clientId: 'client-a', storeId: 'store-1', tab: 'all', limit: 500 });
assert.equal(store1.total, 60, 'store scope halves the tenant rows');
assert.ok(store1.rows.every(r => r.store_id === 'store-1'));
assert.equal(buildOrdersPageQuery({ limit: 1000 }).limit, 200, 'limit is capped');
assert.equal(buildOrdersPageQuery({ limit: 1 }).limit, 5, 'limit has a floor');
assert.equal(buildOrdersPageQuery({ offset: -50 }).offset, 0, 'negative offset is clamped');
assert.equal(buildOrdersPageQuery({ tab: 'nonsense' }).tab, 'nonsense', 'unknown tab is passed through as an unfiltered tab');

console.log('Orders page query SQL PASS: tabs, search, source, date range, sorting, pagination, counts, tenant and store scoping');
