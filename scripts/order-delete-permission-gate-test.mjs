import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';

const src = readFileSync(new URL('../public/v2/modules-v38-order-delete.js', import.meta.url), 'utf8');

// The delete button must be gated on the same rule the API enforces:
// a staff account (role !== 'client') that actually holds `orders_delete`.
assert.match(src, /orders_delete/, 'the delete gate must check the orders_delete permission');
assert.match(src, /me\.role==='client'/, 'the delete gate must exclude client accounts');
assert.ok(
  !/\[['"]admin['"]\s*,\s*['"]client['"]\s*,\s*['"]ops['"]\]/.test(src),
  'the delete gate must not fall back to a hard-coded role list'
);
assert.match(src, /data-v38-order-delete/, 'the delete button hook must stay wired');
assert.match(src, /customer-service\/orders\/\$\{encodeURIComponent\(orderId\)\}\/delete/, 'the delete button must call the delete endpoint');

console.log('order-delete permission gate: PASS');
