/* حارس تركيب: صفحة الأوردرات المترقّمة لازم تتركّب في مدخل الإنتاج
   قبل تحويل /api/* إلى الـPreview Worker، وعلى dataEnv (قاعدة الـPreview). */
import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';

const read = path => readFileSync(new URL('../' + path, import.meta.url), 'utf8');

const production = read('src/index-production-mobile-update.js');
const legacy = read('src/index-production-jt-history.js');
const route = read('src/orders-page-route.js');

const mountAt = production.indexOf('handleOrdersPage({request');
const previewAt = production.indexOf('if(shouldUsePreviewBackend(request))');
assert.ok(mountAt > 0, 'the paged orders route must be mounted in the production entry');
assert.ok(previewAt > 0, 'the production entry must still forward /api/* to Preview');
assert.ok(mountAt < previewAt, 'the paged orders route must run BEFORE the /api/* Preview forwarding');
assert.match(
  production.slice(mountAt, mountAt + 120),
  /env:dataEnv/,
  'the paged orders route must read the canonical (Preview) database, not Production D1'
);
assert.ok(
  !legacy.includes('handleOrdersPage'),
  'the paged orders route must not be mounted inside the chain that only runs after Preview forwarding'
);
assert.match(route, /url\.pathname === '\/api\/orders\/page'/, 'the route must match /api/orders/page');
assert.match(route, /if\s*\(\(!isPage\s*&&\s*!isSummary\)\s*\|\|\s*request\.method\s*!==\s*'GET'\)\s*return null;/, 'the route must guard unmatched paths and non-GET methods');
assert.match(route, /export async function handleOrdersPage/, 'the route module must export handleOrdersPage');
assert.match(route, /requirePermission\(me, 'orders', 'read'\)/, 'the route must require orders read permission');

console.log('Orders page route mount PASS: mounted in production before Preview forwarding, on dataEnv, with permission guard');
