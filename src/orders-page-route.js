/* GET /api/orders/page — صفحة أوردرات واحدة بالفلترة والفرز والعدّ على السيرفر.
   قراءة بس: مفيش أي كتابة أو migration. */
import { requirePermission } from './access-control.js';
import { scopeRequest } from './store-scope.js';
import { buildOrdersPageQuery } from './orders-page-query.js';

const json = (data, status = 200) => new Response(JSON.stringify(data), {
  status,
  headers: { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' }
});

const ORDER_COLS = 'id, client_id, store_id, ref, customer_id, date, name, phone, gov, address, product, product_id, variant_id, product_note, unit_price, qty, total, discount_amount, coupon_code, product_cost, shipping_cost, other_cost, source, note, awb, state, checkpoint, signed_at, collected_at, defer_until, refund_amount, return_type, restocked, contact_log, history, created_at';

const parseJsonArr = value => {
  try { const parsed = JSON.parse(value); return Array.isArray(parsed) ? parsed : []; } catch { return []; }
};

const paymentFromHistory = history => {
  const entries = parseJsonArr(history);
  for (let i = entries.length - 1; i >= 0; i -= 1) {
    const entry = entries[i];
    if (entry && typeof entry === 'object' && typeof entry.paymentStatus === 'string') return { status: entry.paymentStatus };
  }
  return { status: '' };
};

const rowToOrder = row => ({
  paymentStatus: paymentFromHistory(row.history).status,
  id: row.id, clientId: row.client_id, storeId: row.store_id || null, ref: row.ref, customerId: row.customer_id, date: row.date, name: row.name, phone: row.phone,
  gov: row.gov, address: row.address, product: row.product, productId: row.product_id, variantId: row.variant_id, productNote: row.product_note,
  unitPrice: row.unit_price, qty: row.qty, total: row.total,
  discountAmount: row.discount_amount || 0, couponCode: row.coupon_code,
  productCost: row.product_cost || 0, shippingCost: row.shipping_cost, otherCost: row.other_cost,
  source: row.source, note: row.note, awb: row.awb, state: row.state,
  checkpoint: row.checkpoint, signedAt: row.signed_at, collectedAt: row.collected_at, deferUntil: row.defer_until,
  refundAmount: row.refund_amount, returnType: row.return_type, restocked: !!row.restocked,
  contactLog: parseJsonArr(row.contact_log), history: parseJsonArr(row.history)
});

async function currentUser(delegate, request, env, ctx) {
  const url = new URL('/api/me', new URL(request.url).origin);
  const response = await delegate.fetch(new Request(url, { method: 'GET', headers: request.headers }), env, ctx);
  const data = await response.clone().json().catch(() => ({}));
  if (!response.ok || !data?.role) {
    throw Object.assign(new Error(data?.error || 'محتاج تسجّل دخول'), { status: response.status === 200 ? 401 : response.status || 401, code: 'AUTH_REQUIRED' });
  }
  return data;
}

export async function handleOrdersPage({ request, env, ctx, delegate }) {
  const url = new URL(request.url);
  const isPage = url.pathname === '/api/orders/page';
  const isSummary = url.pathname === '/api/mobile/summary';
  if ((!isPage && !isSummary) || request.method !== 'GET') return null;
  try {
    const me = await currentUser(delegate, request, env, ctx);
    requirePermission(me, 'orders', 'read');
    const requested = String(url.searchParams.get('clientId') || me.clientId || '').trim();
    if (!requested) return json({ error: 'تعذر تحديد حساب المتجر', code: 'CLIENT_ID_REQUIRED' }, 400);
    if (me.clientId && me.role !== 'admin' && String(me.clientId) !== requested) {
      return json({ error: 'مش مسموح الوصول لبيانات متجر آخر', code: 'TENANT_ISOLATION' }, 403);
    }
    const scoped = await scopeRequest(request, env, me, requested);
    const storeId = scoped?.scope?.storeId || null;
    const params = url.searchParams;
    if (isSummary) return await mobileSummary({ env, params, clientId: requested, storeId });
    const plan = buildOrdersPageQuery({
      clientId: requested,
      storeId,
      limit: params.get('limit'),
      offset: params.get('offset'),
      tab: params.get('tab'),
      q: params.get('q'),
      source: params.get('source'),
      from: params.get('from'),
      to: params.get('to'),
      sort: params.get('sort'),
      dir: params.get('dir')
    });
    // Lightweight change probe for polling: GET /api/orders/page?probe=1
    // Returns only the aggregates the screen already shows (total + per-state counts),
    // so a client can detect any change (new order, status move, delete) without
    // downloading rows. Read-only; no schema change. Compare the token with the
    // previous one and reload only when it differs.
    if (String(params.get('probe') || '') === '1') {
      const probeTotalRow = await env.DB.prepare(plan.totalSql).bind(...plan.totalBinds).first();
      const { results: probeStateRows } = await env.DB.prepare(plan.countsSql).bind(...plan.countsBinds).all();
      const probeCounts = {};
      for (const row of probeStateRows || []) probeCounts[row.state || 'unknown'] = Number(row.c) || 0;
      const latestDateSql = plan.totalSql.replace(
        'SELECT COUNT(*) AS total FROM orders',
        "SELECT MAX(CASE WHEN date GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' THEN date END) AS latestDate FROM orders"
      );
      const latestRow = await env.DB.prepare(latestDateSql).bind(...plan.totalBinds).first();
      const token = JSON.stringify([Number(probeTotalRow?.total) || 0, probeCounts]);
      return json({
        probe: true,
        token,
        total: Number(probeTotalRow?.total) || 0,
        counts: probeCounts,
        latestDate: latestRow?.latestDate || null,
        rows: [],
        limit: plan.limit,
        offset: plan.offset,
        tab: plan.tab,
        sort: plan.sort,
        dir: plan.dir
      });
    }
    const totalRow = await env.DB.prepare(plan.totalSql).bind(...plan.totalBinds).first();
    const { results } = await env.DB.prepare(plan.pageSql).bind(...plan.pageBinds).all();
    const { results: stateRows } = await env.DB.prepare(plan.countsSql).bind(...plan.countsBinds).all();
    const counts = {};
    for (const row of stateRows || []) counts[row.state || 'unknown'] = Number(row.c) || 0;
    return json({
      rows: (results || []).map(rowToOrder),
      total: Number(totalRow?.total) || 0,
      counts,
      limit: plan.limit,
      offset: plan.offset,
      tab: plan.tab,
      sort: plan.sort,
      dir: plan.dir
    });
  } catch (error) {
    return json({ error: error?.message || 'تعذر تحميل صفحة الطلبات', code: error?.code || 'ORDERS_PAGE_FAILED' }, error?.status || 500);
  }
}

// GET /api/mobile/summary — small aggregate snapshot for the mobile home screen.
// Read-only: no schema change, no migration. Same tenant/store scoping as the
// orders page. Period filter is optional (from/to on the order date).
const SUMMARY_STATES = ['pending', 'no_answer', 'confirmed', 'preparing', 'shipped', 'signed', 'collected', 'cancelled'];
const CONFIRMED_STATES = ['confirmed', 'preparing', 'shipped', 'signed', 'collected'];
const DELIVERED_STATES = ['signed', 'collected'];

async function mobileSummary({ env, params, clientId, storeId }) {
  const where = ['client_id = ?'];
  const binds = [clientId];
  if (storeId) { where.push('store_id = ?'); binds.push(storeId); }
  const from = String(params.get('from') || '').trim();
  const to = String(params.get('to') || '').trim();
  if (from) { where.push("date(COALESCE(NULLIF(TRIM(date),''),created_at)) >= date(?)"); binds.push(from); }
  if (to) { where.push("date(COALESCE(NULLIF(TRIM(date),''),created_at)) <= date(?)"); binds.push(to); }
  const whereSql = `WHERE ${where.join(' AND ')}`;
  const recentLimit = Math.min(20, Math.max(1, Number(params.get('limit')) || 10));

  const { results: stateRows } = await env.DB.prepare(
    `SELECT state, COUNT(*) AS c FROM orders ${whereSql} GROUP BY state`
  ).bind(...binds).all();

  const counts = {};
  for (const key of SUMMARY_STATES) counts[key] = 0;
  let total = 0;
  for (const row of stateRows || []) {
    const key = row.state || 'unknown';
    const value = Number(row.c) || 0;
    counts[key] = value;
    total += value;
  }

  const totals = await env.DB.prepare(
    `SELECT COALESCE(SUM(total),0) AS revenue_all,
            COALESCE(SUM(CASE WHEN state IN ('signed','collected') THEN total ELSE 0 END),0) AS revenue_collected,
            COALESCE(AVG(total),0) AS avg_total
       FROM orders ${whereSql}`
  ).bind(...binds).first();

  const { results: recentRows } = await env.DB.prepare(
    `SELECT id, ref, name, state, total, date, created_at
       FROM orders ${whereSql}
      ORDER BY COALESCE(NULLIF(TRIM(date),''),created_at) DESC, created_at DESC
      LIMIT ?`
  ).bind(...binds, recentLimit).all();

  const confirmed = CONFIRMED_STATES.reduce((sum, key) => sum + (counts[key] || 0), 0);
  const delivered = DELIVERED_STATES.reduce((sum, key) => sum + (counts[key] || 0), 0);
  const pct = value => (total ? Math.round((value / total) * 1000) / 10 : 0);

  return json({
    ok: true,
    generatedAt: new Date().toISOString(),
    scope: { clientId, storeId: storeId || null, from: from || null, to: to || null },
    total,
    counts,
    revenue: {
      all: Math.round(Number(totals?.revenue_all) || 0),
      collected: Math.round(Number(totals?.revenue_collected) || 0)
    },
    avgOrderValue: Math.round(Number(totals?.avg_total) || 0),
    rates: { confirmation: pct(confirmed), delivery: pct(delivered) },
    recentLimit,
    recent: (recentRows || []).map(row => ({
      id: row.id,
      ref: row.ref || null,
      name: row.name || null,
      state: row.state || null,
      total: Math.round(Number(row.total) || 0),
      date: row.date || null,
      createdAt: row.created_at || null
    }))
  });
        }
