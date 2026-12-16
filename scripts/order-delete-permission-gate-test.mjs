import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';

const read = path => readFileSync(new URL(path, import.meta.url), 'utf8');

// The order delete button is injected by modules-v39-stock-batches.js. It must be
// gated on the same rule the API enforces: a staff account (role !== 'client')
// that actually holds `orders_delete`.
const v39 = read('../public/v2/modules-v39-stock-batches.js');
assert.match(v39, /orders_delete/, 'the order delete gate must check the orders_delete permission');
assert.match(v39, /role!=='client'/, 'the order delete gate must exclude client accounts');
assert.match(v39, /if\(canOrdersDelete\)document\.querySelectorAll\('#root \[data-order-v27\]/, 'the order delete buttons must be guarded by canOrdersDelete');
assert.ok(
  !/if\(!await canManage\(\)\)return;/.test(v39),
  'the blanket role gate must not come back for destructive actions'
);
assert.match(v39, /canProductsDelete/, 'product delete must keep its own rule (a client may delete its own products)');

// The v38 module is the older hook: keep it on the same permission rule.
const v38 = read('../public/v2/modules-v38-order-delete.js');
assert.match(v38, /orders_delete/, 'the v38 delete gate must check the orders_delete permission');
assert.match(v38, /me\.role==='client'/, 'the v38 delete gate must exclude client accounts');
assert.ok(
  !/\[['"]admin['"]\s*,\s*['"]client['"]\s*,\s*['"]ops['"]\]/.test(v38),
  'the v38 delete gate must not fall back to a hard-coded role list'
);
assert.match(v38, /data-v38-order-delete/, 'the v38 delete button hook must stay wired');
assert.match(v38, /customer-service\/orders\/\$\{encodeURIComponent\(orderId\)\}\/delete/, 'the v38 delete button must call the delete endpoint');

console.log('order-delete permission gate: PASS');
