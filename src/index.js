import {paymentFromHistory,createProviderPaymentEvent,appendProviderPaymentEvent} from './order-payment-status.js';
/**
 * كن أونلاين — Cloudflare Worker
 * ---------------------------------------------------------------------------
 * بيعمل ٤ حاجات:
 *   1. بيقدّم الداشبورد من مجلد public
 *   2. API محمي بجلسة — كل عميل بيشوف بياناته هو بس
 *   3. بيستقبل ويبهوك إيزي أوردرز والتتبع
 *   4. كل ساعتين بيحدّث حالة شحنات J&T
 *
 * الدخول بإيميل وكلمة مرور — الاتنين بيتطابقوا مع جدول users في قاعدة البيانات.
 * كلمة المرور متخزّنة مشفّرة بـ PBKDF2-SHA256 (١٠٠ ألف تكرار + ملح عشوائي).
 *
 * الأسرار بتتحط من لوحة Cloudflare مش في الكود:
 *   SESSION_SECRET · EASYORDERS_WEBHOOK_SECRET · TRACKING_API_KEY · TRACKING_PROVIDER
 * ---------------------------------------------------------------------------
 */

const COOKIE = 'ko_session';
const WEEK = 60 * 60 * 24 * 7;

/* ---------- أدوات ---------- */
const json = (data, status = 200, headers = {}) =>
  new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json; charset=utf-8', ...headers }
  });

const b64url = {
  enc: s => btoa(unescape(encodeURIComponent(s))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, ''),
  dec: s => decodeURIComponent(escape(atob(s.replace(/-/g, '+').replace(/_/g, '/'))))
};

async function hmac(value, secret) {
  const key = await crypto.subtle.importKey(
    'raw', new TextEncoder().encode(secret),
    { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']
  );
  const sig = await crypto.subtle.sign('HMAC', key, new TextEncoder().encode(value));
  return [...new Uint8Array(sig)].map(b => b.toString(16).padStart(2, '0')).join('');
}

/** المقارنة بتاخد نفس الوقت دايماً — بتمنع تخمين التوكن بقياس زمن الرد */
function safeEqual(a, b) {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

/* ---------- تشفير كلمات المرور ---------- */
const PBKDF2_ITERATIONS = 100000;
const MIN_PASSWORD = 8;
const MAX_FAILS = 5;
const LOCK_MINUTES = 15;

const toB64 = bytes => btoa(String.fromCharCode(...bytes));
const fromB64 = str => Uint8Array.from(atob(str), c => c.charCodeAt(0));
const round2 = n => Math.round((Number(n) || 0) * 100) / 100;

async function derive(password, salt, iterations) {
  const key = await crypto.subtle.importKey(
    'raw', new TextEncoder().encode(password), 'PBKDF2', false, ['deriveBits']
  );
  const bits = await crypto.subtle.deriveBits(
    { name: 'PBKDF2', salt, iterations, hash: 'SHA-256' }, key, 256
  );
  return new Uint8Array(bits);
}

/** بيرجّع نص واحد فيه الخوارزمية والتكرارات والملح والبصمة */
async function hashPassword(password) {
  const salt = crypto.getRandomValues(new Uint8Array(16));
  const hash = await derive(password, salt, PBKDF2_ITERATIONS);
  return `pbkdf2$${PBKDF2_ITERATIONS}$${toB64(salt)}$${toB64(hash)}`;
}

/** المقارنة بتاخد نفس الوقت دايماً — ما بتسربش معلومة من زمن الرد */
async function verifyPassword(password, stored) {
  const parts = String(stored || '').split('$');
  if (parts.length !== 4 || parts[0] !== 'pbkdf2') return false;
  const iterations = Number(parts[1]);
  if (!iterations || iterations > 500000) return false;
  try {
    const hash = await derive(password, fromB64(parts[2]), iterations);
    return safeEqual(toB64(hash), parts[3]);
  } catch { return false; }
}

/* ---------- قفل الحساب بعد محاولات فاشلة ----------
   العدّاد ده إجراء حماية، مش جزء من التحقق من كلمة المرور. لو أي كتابة فيه فشلت
   (تعارض في الجدول، صلاحية، أي خطأ D1) لازم الدخول يكمل ويقول «الإيميل أو كلمة
   المرور غير صحيحة»، ما يتحولش لخطأ سيرفر 500 زي ما كان بيحصل مع أي حساب سبق
   إنه جرّب كلمة مرور غلط مرة. كل فشل بيتسجل في اللوج بالكود الحقيقي. */
async function checkLock(env, email) {
  try {
    const row = await env.DB.prepare('SELECT fails, locked_until FROM login_attempts WHERE email = ?')
      .bind(email).first();
    if (!row || !row.locked_until) return null;
    const until = new Date(row.locked_until);
    if (Number.isNaN(until.getTime())) return null;
    if (until > new Date()) return Math.max(1, Math.ceil((until - new Date()) / 60000));
    return null;
  } catch (error) {
    console.error('login_lock_check_failed', error?.message || String(error));
    return null;
  }
}

async function recordFail(env, email) {
  try {
    const row = await env.DB.prepare('SELECT fails FROM login_attempts WHERE email = ?').bind(email).first();
    const fails = (Number(row && row.fails) || 0) + 1;
    const locked = fails >= MAX_FAILS
      ? new Date(Date.now() + LOCK_MINUTES * 60000).toISOString()
      : null;
    const nextFails = locked ? 0 : fails;
    // Plain UPDATE + INSERT instead of ON CONFLICT: the upsert threw on the second attempt for
    // an email that already had a row, which reached the user as «حصل خطأ في السيرفر».
    const updated = await env.DB.prepare(
      'UPDATE login_attempts SET fails = ?, locked_until = ? WHERE email = ?'
    ).bind(nextFails, locked, email).run();
    const changed = Number(updated?.meta?.changes ?? updated?.changes ?? 0);
    if (!changed) {
      await env.DB.prepare(
        'INSERT INTO login_attempts (email, fails, locked_until) VALUES (?,?,?)'
      ).bind(email, nextFails, locked).run();
    }
    return MAX_FAILS - fails;
  } catch (error) {
    console.error('login_attempt_record_failed', error?.message || String(error));
    return MAX_FAILS;
  }
}

const clearFails = (env, email) =>
  env.DB.prepare('DELETE FROM login_attempts WHERE email = ?').bind(email).run()
    .catch(error => console.error('login_clear_attempts_failed', error?.message || String(error)));

/* ---------- تطبيع أرقام التليفونات ---------- */
/** بيرجّع رقم مصري (01xxxxxxxxx) أو سعودي (05xxxxxxxx) نضيف، أو null لو الشكل غلط */
function normalizePhone(raw) {
  let d = String(raw || '').replace(/[^\d]/g, '');
  if (d.startsWith('0020')) d = '0' + d.slice(4);
  else if (d.startsWith('20') && d.length === 12) d = '0' + d.slice(2);
  else if (d.startsWith('00966')) d = '0' + d.slice(5);
  else if (d.startsWith('966') && d.length === 12) d = '0' + d.slice(3);
  if (/^01[0-9]{9}$/.test(d)) return d;   // مصر: ١١ رقم
  if (/^05[0-9]{8}$/.test(d)) return d;   // السعودية: ١٠ أرقام
  return null;
}

/* ---------- الأدوار والصلاحيات ---------- */
/* كل دور بياخد أقل صلاحيات تكفّي شغله — مش أكتر */
const ROLES = {
  admin:      { label:'مدير',          perms:['orders','orders_delete','entries','finance','clients','users','settings','products','inventory','customers','procurement','marketing'] },
  ops:        { label:'تشغيل وشحن',    perms:['orders','entries','products','inventory','customers','procurement','marketing'] },
  marketing:  { label:'تسويق',         perms:['marketing','orders_view','customers','products','inventory'] },
  support:    { label:'خدمة عملاء',    perms:['orders','customers'] },
  accountant: { label:'محاسب',         perms:['finance','orders_view'] },
  viewer:     { label:'مشاهدة فقط',    perms:['orders_view'] },
  client:     { label:'عميل',          perms:[] }
};
const permsOf = role => (ROLES[role] || ROLES.client).perms;
const can = (user, perm) => permsOf(user.role).includes(perm);
const isStaff = user => user.role !== 'client';

/* ---------- جدول الحسابات ---------- */
const publicUser = u => ({
  id: u.id, email: u.email, name: u.name || '', role: u.role, clientId: u.client_id,
  status: u.status, lastLogin: u.last_login
});

const findUserByEmail = (env, email) =>
  env.DB.prepare('SELECT * FROM users WHERE email = ?').bind(email).first();

async function countUsers(env) {
  const r = await env.DB.prepare('SELECT COUNT(*) AS n FROM users').first();
  return (r && r.n) || 0;
}

async function passwordVersion(hash) {
  const d = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(String(hash || '')));
  return Array.from(new Uint8Array(d), x => x.toString(16).padStart(2, '0')).join('').slice(0, 16);
}

async function makeSession(payload, secret) {
  const body = b64url.enc(JSON.stringify({ ...payload, jti: crypto.randomUUID(), exp: Math.floor(Date.now() / 1000) + WEEK }));
  return `${body}.${await hmac(body, secret)}`;
}

async function readSession(request, secret, env) {
  const raw = (request.headers.get('Cookie') || '')
    .split(';').map(c => c.trim()).find(c => c.startsWith(COOKIE + '='));
  if (!raw) return null;
  const [body, sig] = raw.slice(COOKIE.length + 1).split('.');
  if (!body || !sig) return null;
  if (!safeEqual(sig, await hmac(body, secret))) return null;
  let p;
  try { p = JSON.parse(b64url.dec(body)); } catch { return null; }
  if (!Number.isFinite(p?.exp) || p.exp <= Math.floor(Date.now() / 1000)) return null;
  const tokenHash = Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(body + '.' + sig))), x => x.toString(16).padStart(2, '0')).join('');
  const revoked = await env.DB.prepare('SELECT token_hash FROM revoked_sessions WHERE token_hash = ?').bind(tokenHash).first();
  if (revoked) return null;
  return { ...p, tokenHash };
}

/* تجديد هادئ للجلسة: المستخدم النشط اللي بيفتح التطبيق أو الداشبورد بياخد
   كوكي جديدة قبل ما تنتهي بـ٣ أيام، فالمراقبة في الخلفية ما بتموتش كل أسبوع.
   اللي مش نشط ما بياخدش حاجة — مدة الجلسة زي ما هي بالحرف. */
const SESSION_RENEW_WINDOW = 60 * 60 * 24 * 3;

async function renewalCookie(session, secret) {
  const left = session.exp - Math.floor(Date.now() / 1000);
  if (!Number.isFinite(left) || left <= 0 || left > SESSION_RENEW_WINDOW) return null;
  const { tokenHash, exp, jti, ...payload } = session;
  const token = await makeSession(payload, secret);
  return `${COOKIE}=${token}; HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age=${WEEK}`;
}

/* ---------- تشفير توكنز التكامل (Meta / EasyOrders / كلمة سر الإيميل) ----------
   AES-GCM بمفتاح مشتق من TOKEN_ENC_KEY. القيم دي بتتخزّن مشفّرة في state
   وبترجع نص عادي بس جوه الـ Worker وقت الاستخدام — أبداً للمتصفح */
async function encKeyFrom(env) {
  if (!env.TOKEN_ENC_KEY) return null;
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(env.TOKEN_ENC_KEY));
  return crypto.subtle.importKey('raw', digest, { name: 'AES-GCM' }, false, ['encrypt', 'decrypt']);
}

async function encryptSecret(plain, env) {
  if (!plain) return plain;
  const key = await encKeyFrom(env);
  if (!key) return plain; /* المفتاح مش متظبط لسه — نسيبها زي ما هي بدل ما نفشل الحفظ */
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const buf = await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, key, new TextEncoder().encode(plain));
  return 'enc$' + toB64(iv) + '$' + toB64(new Uint8Array(buf));
}

async function decryptSecret(value, env) {
  if (!value || !String(value).startsWith('enc$')) return value; /* مش مشفّرة (أو المفتاح ناقص) */
  const parts = String(value).split('$');
  if (parts.length !== 3) return null;
  const key = await encKeyFrom(env);
  if (!key) return null;
  try {
    const iv = fromB64(parts[1]);
    const buf = await crypto.subtle.decrypt({ name: 'AES-GCM', iv }, key, fromB64(parts[2]));
    return new TextDecoder().decode(buf);
  } catch { return null; }
}

/** آخر ٤ حروف بس — كفاية للعميل يتأكد إنه سجّل التوكن الصح من غير ما نعرضه كامل */
const maskTail = s => s ? '••••' + String(s).slice(-4) : '';

const SECRET_FIELDS = ['metaToken', 'easyOrdersToken', 'emailPassword'];

/** لأي حالة عندها clients: بتشفّر كل حقل سري قبل التخزين */
async function encryptClientSecrets(state, env) {
  for (const c of (state.clients || [])) {
    for (const f of SECRET_FIELDS) {
      if (c[f] && !String(c[f]).startsWith('enc$')) c[f] = await encryptSecret(c[f], env);
    }
  }
  return state;
}

/** بيرجّع الحقول السرية لنص عادي — يُستخدم جوه الـ Worker بس بعد القراءة من القاعدة */
async function decryptClientSecrets(state, env) {
  for (const c of (state.clients || [])) {
    for (const f of SECRET_FIELDS) {
      if (c[f]) c[f] = await decryptSecret(c[f], env);
    }
  }
  return state;
}

/** نسخة آمنة للمتصفح — الحقول السرية بتتشال وبيتحط مكانها Set:true/false + آخر ٤ حروف */
function maskClientSecrets(state) {
  const clone = JSON.parse(JSON.stringify(state));
  (clone.clients || []).forEach(c => {
    for (const f of SECRET_FIELDS) {
      const had = !!c[f];
      const tail = had ? maskTail(c[f]) : '';
      delete c[f];
      c[f + 'Set'] = had;
      if (had) c[f + 'Tail'] = tail;
    }
  });
  return clone;
}

/** لو المتصفح ما بعتش قيمة جديدة لحقل سري (سايبه فاضي)، نرجّع القديم بدل ما نمسحه */
function preserveUntouchedSecrets(newState, oldState) {
  const oldById = new Map((oldState.clients || []).map(c => [c.id, c]));
  (newState.clients || []).forEach(c => {
    const old = oldById.get(c.id);
    if (!old) return;
    for (const f of SECRET_FIELDS) {
      if (c[f] === undefined || c[f] === null) {
        if (old[f] !== undefined) c[f] = old[f];
      } else if (c[f] === '') {
        delete c[f]; /* فاضي صريح = امسح التوكن */
      }
    }
  });
  return newState;
}

/* ---------- قاعدة البيانات ---------- */
const EMPTY_STATE = agencyEmail => ({
  agency: { name: 'كن أونلاين', adminEmail: agencyEmail },
  clients: [], entries: [], funding: []
});

async function loadState(env) {
  const row = await env.DB.prepare('SELECT json FROM state WHERE id = 1').first();
  if (row && row.json) return decryptClientSecrets(JSON.parse(row.json), env);
  const fresh = EMPTY_STATE('');
  await saveState(env, fresh);
  return fresh;
}

async function saveState(env, state) {
  const toStore = await encryptClientSecrets(JSON.parse(JSON.stringify(state)), env);
  await env.DB.prepare(
    `INSERT INTO state (id, json, updated_at) VALUES (1, ?, ?)
     ON CONFLICT(id) DO UPDATE SET json = excluded.json, updated_at = excluded.updated_at`
  ).bind(JSON.stringify(toStore), new Date().toISOString()).run();
}

const ORDER_COLS = 'id, client_id, store_id, ref, customer_id, date, name, phone, gov, address, product, product_id, variant_id, product_note, unit_price, qty, total, discount_amount, coupon_code, product_cost, shipping_cost, other_cost, source, note, awb, state, checkpoint, signed_at, collected_at, defer_until, refund_amount, return_type, restocked, contact_log, history, created_at';

const parseJsonArr = s => { try { const v = JSON.parse(s); return Array.isArray(v) ? v : []; } catch { return []; } };

const rowToOrder = r => ({
  paymentStatus: paymentFromHistory(r.history).status,
  id: r.id, clientId: r.client_id, storeId: r.store_id || null, ref: r.ref, customerId: r.customer_id, date: r.date, name: r.name, phone: r.phone,
  gov: r.gov, address: r.address, product: r.product, productId: r.product_id, variantId: r.variant_id, productNote: r.product_note,
  unitPrice: r.unit_price, qty: r.qty, total: r.total,
  discountAmount: r.discount_amount || 0, couponCode: r.coupon_code,
  productCost: r.product_cost || 0, shippingCost: r.shipping_cost, otherCost: r.other_cost,
  source: r.source, note: r.note, awb: r.awb, state: r.state,
  checkpoint: r.checkpoint, signedAt: r.signed_at, collectedAt: r.collected_at, deferUntil: r.defer_until,
  refundAmount: r.refund_amount, returnType: r.return_type, restocked: !!r.restocked,
  contactLog: parseJsonArr(r.contact_log), history: parseJsonArr(r.history)
});

// Server-generated history appends must be atomic: a concurrent verified
// payment callback must never be erased by an outdated staff read.
const safeOrderHistorySql = "CASE WHEN json_valid(history) THEN CASE WHEN json_type(history)='array' THEN history ELSE '[]' END ELSE '[]' END";

/** الأوردرات اللي كانت مؤجّلة ووصل معادها ترجع تلقائي لـ"جاري التأكيد" —
    بيتنفّذ في أول أي قراءة عشان محتاجين مجدول (cron) منفصل */
async function returnDueDeferredOrders(env) {
  const today = new Date().toISOString().slice(0, 10);
  const { results } = await env.DB.prepare(
    "SELECT id, history FROM orders WHERE state = 'deferred' AND defer_until IS NOT NULL AND defer_until <= ?"
  ).bind(today).all();
  for (const r of (results || [])) {
    const event = { state: 'pending', at: new Date().toISOString(), note: 'رجع تلقائي من التأجيل' };
    await env.DB.prepare(`UPDATE orders SET state=?,checkpoint=?,
      history=json_insert(${safeOrderHistorySql},'$[#]',json(?))
      WHERE id=? AND state='deferred' AND defer_until IS NOT NULL AND defer_until<=?`)
      .bind('pending', STATE_TEXT.pending, JSON.stringify(event), r.id, today).run();
  }
}

async function defaultStoreId(env, clientId) {
  if (!clientId) return null;
  const row = await env.DB.prepare(
    "SELECT id FROM stores WHERE client_id=? AND status='active' ORDER BY is_default DESC,created_at LIMIT 1"
  ).bind(clientId).first().catch(() => null);
  return row?.id || null;
}

async function listOrders(env, clientId, storeId = null) {
  await returnDueDeferredOrders(env);
  const q = clientId && storeId
    ? env.DB.prepare(`SELECT ${ORDER_COLS} FROM orders WHERE client_id = ? AND store_id = ? ORDER BY date DESC LIMIT 2000`).bind(clientId, storeId)
    : clientId
    ? env.DB.prepare(`SELECT ${ORDER_COLS} FROM orders WHERE client_id = ? ORDER BY date DESC LIMIT 2000`).bind(clientId)
    : env.DB.prepare(`SELECT ${ORDER_COLS} FROM orders ORDER BY date DESC LIMIT 2000`);
  const { results } = await q.all();
  return (results || []).map(rowToOrder);
}

async function insertOrder(env, o) {
  if (!o.storeId) o.storeId = await defaultStoreId(env, o.clientId);
  const initialHistory = o.history || [{ state: o.state || 'pending', at: new Date().toISOString() }];
  await env.DB.prepare(
    `INSERT INTO orders (${ORDER_COLS}) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
     ON CONFLICT(id) DO UPDATE SET
       state = excluded.state, checkpoint = excluded.checkpoint,
       awb = COALESCE(excluded.awb, orders.awb),
       ref = COALESCE(excluded.ref, orders.ref),
       customer_id = COALESCE(excluded.customer_id, orders.customer_id),
       variant_id = COALESCE(excluded.variant_id, orders.variant_id),
       shipping_cost = COALESCE(excluded.shipping_cost, orders.shipping_cost),
       other_cost = COALESCE(excluded.other_cost, orders.other_cost),
       signed_at = COALESCE(excluded.signed_at, orders.signed_at),
       collected_at = COALESCE(excluded.collected_at, orders.collected_at),
       product_note = COALESCE(excluded.product_note, orders.product_note),
       defer_until = COALESCE(excluded.defer_until, orders.defer_until),
       refund_amount = COALESCE(excluded.refund_amount, orders.refund_amount),
       return_type = COALESCE(excluded.return_type, orders.return_type),
       restocked = COALESCE(excluded.restocked, orders.restocked),
       discount_amount = COALESCE(excluded.discount_amount, orders.discount_amount),
       coupon_code = COALESCE(excluded.coupon_code, orders.coupon_code)`
  ).bind(
    o.id, o.clientId, o.storeId || null, o.ref || null, o.customerId || null, o.date, o.name || '', o.phone || '', o.gov || '', o.address || '',
    o.product || '', o.productId || null, o.variantId || null, o.productNote || null, o.unitPrice || 0, o.qty || 1, o.total || 0,
    o.discountAmount ? Number(o.discountAmount) : 0, o.couponCode || null,
    o.productCost || 0,
    o.shippingCost === undefined || o.shippingCost === null ? null : Number(o.shippingCost),
    o.otherCost === undefined || o.otherCost === null ? null : Number(o.otherCost),
    o.source || '', o.note || '', o.awb || null, o.state || 'pending', o.checkpoint || '',
    o.signedAt || null, o.collectedAt || null, o.deferUntil || null,
    o.refundAmount === undefined || o.refundAmount === null ? null : Number(o.refundAmount),
    o.returnType || null, o.restocked ? 1 : 0,
    JSON.stringify(o.contactLog || []), JSON.stringify(initialHistory), new Date().toISOString()
  ).run();
  return o;
}

/** بتدوّر على عميل بنفس رقم التليفون لنفس المتجر — لو موجود بترجّعه (وتكمّل أي بيانات ناقصة)،
    لو مش موجود بتعمل واحد جديد. لو الرقم مش صالح بترجّع null وتفضل الأوردر من غير ربط. */
async function findOrCreateCustomer(env, clientId, storeId, { name, phone, gov, address }) {
  const normalized = normalizePhone(phone);
  if (!normalized) return null;
  const existing = await env.DB.prepare(
    'SELECT id, name, gov, address FROM customers WHERE client_id = ? AND store_id IS ? AND phone = ?'
  ).bind(clientId, storeId || null, normalized).first();
  if (existing) {
    /* لو أول مرة اتسجل العميل من غير اسم/عنوان وجالنا دلوقتي، نكمّلهم من غير ما نمسح حاجة موجودة */
    const patches = {};
    if (!existing.name && name) patches.name = name;
    if (!existing.gov && gov) patches.gov = gov;
    if (!existing.address && address) patches.address = address;
    if (Object.keys(patches).length) {
      await env.DB.prepare('UPDATE customers SET name = ?, gov = ?, address = ? WHERE id = ?')
        .bind(patches.name || existing.name, patches.gov || existing.gov,
          patches.address || existing.address, existing.id).run();
    }
    return existing.id;
  }
  const id = 'CUS-' + crypto.randomUUID().slice(0, 8).toUpperCase();
  await env.DB.prepare(
    'INSERT INTO customers (id, client_id, store_id, name, phone, gov, address, tags, note, created_at) VALUES (?,?,?,?,?,?,?,?,?,?)'
  ).bind(id, clientId, storeId || null, name || '', normalized, gov || '', address || '', '[]', '', new Date().toISOString()).run();
  return id;
}

/** بيحط رسالة في طابور الواتساب — أجنت خارجي (متصل بنفس رقم واتساب الوكالة) بيسحبها ويبعتها */
async function queueWhatsAppMessage(env, { clientId, storeId, orderId, phone, message, kind }) {
  if (!phone) return;
  try {
    await env.DB.prepare(
      'INSERT INTO whatsapp_outbox (id, client_id, store_id, order_id, phone, message, kind, status, created_at) VALUES (?,?,?,?,?,?,?,?,?)'
    ).bind('WAO-' + crypto.randomUUID().slice(0, 10).toUpperCase(), clientId, storeId || null, orderId, phone, message,
      kind, 'pending', new Date().toISOString()).run();
  } catch (e) { console.error('queueWhatsAppMessage failed', e); }
}

function confirmMessageFor(o, clientName) {
  return `مرحباً ${o.name || ''}، إحنا من ${clientName || 'المتجر'}. حابين نأكد طلبك:\n`
    + `المنتج: ${o.product || ''}${(o.qty && o.qty > 1) ? (' × ' + o.qty) : ''}\n`
    + `الإجمالي: ${o.total || 0} جنيه\n`
    + `العنوان: ${o.address || o.gov || ''}\n`
    + `كود الطلب: ${o.id}\n`
    + `تقدر تأكدلنا الطلب؟`;
}
function shippingMessageFor(o) {
  return `يا ${o.name || ''}، جاري شحن طلبك رقم ${o.id}${o.awb ? (' (رقم البوليصة ' + o.awb + ')') : ''}. هيوصلك قريب إن شاء الله 📦`;
}

/** محفظة الاشتراك — بتخصم رسم ثابت لكل أوردر جديد بيدخل النظام (مش تحديثات لأوردر موجود) */
async function chargeWalletForOrder(env, clientId, storeId = null) {
  try {
    const state = await loadState(env);
    const client = state.clients.find(c => c.id === clientId);
    if (!client) return;
    const fee = Number(client.walletFeePerOrder) || 0;
    if (fee <= 0) return;
    client.walletBalance = round2((Number(client.walletBalance) || 0) - fee);
    await saveState(env, state);
    await env.DB.prepare(
      'INSERT INTO wallet_log (id, client_id, store_id, type, amount, balance_after, note, created_at, created_by) VALUES (?,?,?,?,?,?,?,?,?)'
    ).bind('WLG-' + crypto.randomUUID().slice(0, 8).toUpperCase(), clientId, storeId || null, 'deduct', fee,
      client.walletBalance, 'خصم تلقائي — أوردر جديد', new Date().toISOString(), 'system').run();
  } catch (e) { console.error('chargeWalletForOrder failed', e); }
}

/** بتسجّل الأوردر، تربطه بملف العميل (حسب رقم التليفون)، تخصم من المحفظة، وتحط رسالة تأكيد في الطابور —
    بس لو فعلاً أوردر جديد.
    opts.skipWhatsApp: للاستيراد الجماعي، عشان ماينفعش نبعت "تأكيد طلب" لمئات الأوردرات القديمة مرة واحدة */
async function insertOrderAndCharge(env, o, clientName, opts) {
  if (!o.storeId) o.storeId = await defaultStoreId(env, o.clientId);
  const existing = await env.DB.prepare('SELECT id FROM orders WHERE id = ?').bind(o.id).first();
  if (!o.customerId) {
    try {
      o.customerId = await findOrCreateCustomer(env, o.clientId, o.storeId, {
        name: o.name, phone: o.phone, gov: o.gov, address: o.address
      });
    } catch (e) { console.error('findOrCreateCustomer failed', e); }
  }
  await insertOrder(env, o);
  if (!existing) {
    await chargeWalletForOrder(env, o.clientId, o.storeId);
    if (!(opts && opts.skipWhatsApp)) {
      await queueWhatsAppMessage(env, {
        clientId: o.clientId, storeId: o.storeId, orderId: o.id, phone: o.phone,
        message: confirmMessageFor(o, clientName), kind: 'confirm'
      });
    }
  }
  return o;
}

/** أول ٣ حروف من الاسم + رقم تسلسلي عالمي يبدأ من ٢٠٠ — لكود الأوردر اليدوي */
function orderNamePrefix(name) {
  const letters = String(name || '').replace(/[^\p{L}]/gu, '').toUpperCase().slice(0, 3);
  return (letters || 'ORD').padEnd(3, 'X');
}
async function nextOrderCode(env, name) {
  const state = await loadState(env);
  state.orderCodeCounter = (Number(state.orderCodeCounter) || 199) + 1;
  await saveState(env, state);
  return orderNamePrefix(name) + state.orderCodeCounter;
}

/* ---------- المنتجات ---------- */
const PRODUCT_COLS = 'id, client_id, store_id, name, sku, category, price, cost, active, stock, low_stock_threshold, created_at';
const TX_COLS = 'id, type, date, category, amount, currency, method, client_id, store_id, note, created_by, created_at';
const rowToProduct = r => ({
  id: r.id, clientId: r.client_id, storeId: r.store_id || null, name: r.name, sku: r.sku, category: r.category || '',
  price: r.price, cost: r.cost, active: r.active,
  stock: r.stock != null ? r.stock : 0,
  lowStockThreshold: r.low_stock_threshold != null ? r.low_stock_threshold : 5
});
const rowToVariant = r => ({
  id: r.id, productId: r.product_id, storeId: r.store_id || null, name: r.name, sku: r.sku,
  stock: r.stock != null ? r.stock : 0, price: r.price, active: r.active
});

async function listProducts(env, clientId, storeId = null) {
  const q = clientId && storeId
    ? env.DB.prepare(`SELECT ${PRODUCT_COLS} FROM products WHERE client_id = ? AND store_id = ? ORDER BY name`).bind(clientId, storeId)
    : clientId
    ? env.DB.prepare(`SELECT ${PRODUCT_COLS} FROM products WHERE client_id = ? ORDER BY name`).bind(clientId)
    : env.DB.prepare(`SELECT ${PRODUCT_COLS} FROM products ORDER BY client_id, name`);
  const { results } = await q.all();
  return (results || []).map(rowToProduct);
}

/** منتجات إيزي أوردرز — لو مش موجودة في كتالوج المتجر تتسجّل تلقائي (بدون تكلفة، الإدارة تحطها بعدين)،
    ولو موجودة وسعرها اتغيّر في إيزي أوردرز بيتحدّث هنا كمان (التكلفة والمخزون بيفضلوا زي ما هم — دول بيتحكم فيهم يدوي) */
async function ensureProductsFromCart(env, clientId, cartItems, requestedStoreId = null) {
  const storeId = requestedStoreId || await defaultStoreId(env, clientId);
  const existing = await listProducts(env, clientId, storeId);
  const byName = new Map(existing.map(p => [String(p.name || '').trim().toLowerCase(), p]));
  for (const item of (cartItems || [])) {
    const name = item.product && item.product.name ? String(item.product.name).trim() : '';
    if (!name) continue;
    const price = Number(item.product.price ?? item.unit_price ?? item.price) || 0;
    const match = byName.get(name.toLowerCase());
    if (!match) {
      const id = 'P-' + crypto.randomUUID().slice(0, 8).toUpperCase();
      await env.DB.prepare(
        `INSERT INTO products (${PRODUCT_COLS}) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)`
      ).bind(id, clientId, storeId, name, '', '', price, 0, 1, 0, 5, new Date().toISOString()).run();
      byName.set(name.toLowerCase(), { id, name, price });
    } else if (price && Number(match.price) !== price) {
      await env.DB.prepare('UPDATE products SET price = ? WHERE id = ?').bind(price, match.id).run();
      match.price = price;
    }
  }
}

/** بيلمّ ملاحظات المنتج (لون/مقاس/اختيارات) من عناصر السلة لأي شكل بيبعته إيزي أوردرز،
    ويرجّعها كسطر واحد يتحط على الأوردر */
function productNoteFromCart(cartItems) {
  const parts = [];
  for (const item of (cartItems || [])) {
    const name = item.product && item.product.name ? String(item.product.name).trim() : '';
    const variantBits = [];
    const variantSources = [].concat(
      item.variations || item.variation || item.attributes || item.options || item.selected_options || []
    );
    if (Array.isArray(variantSources)) {
      variantSources.forEach(v => {
        if (!v) return;
        if (typeof v === 'string') variantBits.push(v);
        else {
          const label = v.name || v.attribute || v.option || '';
          const value = v.value || v.option_value || v.selected || '';
          if (label || value) variantBits.push([label, value].filter(Boolean).join(': '));
        }
      });
    }
    if (item.color) variantBits.push(`اللون: ${item.color}`);
    if (item.size) variantBits.push(`المقاس: ${item.size}`);
    if (item.notes || item.note) variantBits.push(String(item.notes || item.note));
    if (variantBits.length) parts.push(`${name ? name + ' — ' : ''}${variantBits.join(' / ')}`);
  }
  return parts.join(' | ');
}

/* ---------- توحيد الحالات ---------- */
const ORDER_STATES = ['pending','confirmed','preparing','shipped','signed','collected','returned','cancelled','deferred'];
const STATE_TEXT = {
  pending:   'جاري التأكيد',
  confirmed: 'تم تأكيد الطلب',
  preparing: 'جاري الشحن',
  shipped:   'تم الشحن',
  signed:    'تم التسليم — تحصيل منتظر',
  collected: 'تم التحصيل',
  returned:  'مرتجع',
  cancelled: 'تم إلغاء الطلب',
  deferred:  'مؤجل'
};
/* signed مش نهائية: J&T سلّم الشحنة بس الفلوس لسه ما وصلتش */
const FINAL = ['collected', 'returned', 'cancelled'];

function mapEasyOrdersStatus(s) {
  const k = String(s || '').toLowerCase().trim();
  const t = {
    pending: 'pending', new: 'pending',
    confirmed: 'confirmed', paid: 'pending', processing: 'preparing',
    shipped: 'shipped', shipping: 'shipped',
    delivered: 'signed', completed: 'signed',
    returned: 'returned', refunded: 'returned', 'مرتجع': 'returned',
    cancelled: 'cancelled', canceled: 'cancelled', rejected: 'cancelled', 'ملغي': 'cancelled'
  };
  return t[k] || 'pending';
}

function mapJTStatus(raw) {
  const t = String(raw || '').toLowerCase();
  const has = (...w) => w.some(x => t.includes(x));
  /* الترتيب مهم: "Return Sign" فيها كلمة sign، فلازم نفحص المرتجع الأول */
  if (has('return', 'rts', 'reject', 'مرتجع', 'راجع', 'إرجاع', 'مرفوض')) return 'returned';
  if (has('cancel', 'ملغي', 'ملغاة')) return 'cancelled';
  if (has('sign', 'delivered', 'تم التسليم', 'تم الاستلام', 'وقّع')) return 'signed';
  return 'shipped';
}

/* ---------- التتبع ---------- */
async function fetchTracking(env, awbs) {
  if (!awbs.length || !env.TRACKING_API_KEY) return [];
  if (env.TRACKING_PROVIDER === 'trackingmore') {
    const q = awbs.map(n => `${encodeURIComponent(n)}:j-t-express-eg`).join(',');
    const r = await fetch(`https://api.trackingmore.com/v4/trackings/get?tracking_numbers=${q}`, {
      headers: { 'Tracking-Api-Key': env.TRACKING_API_KEY, 'Content-Type': 'application/json' },
      signal: AbortSignal.timeout(12000)
    });
    if (!r.ok) throw new Error('trackingmore ' + r.status);
    const j = await r.json();
    return (j.data || []).map(it => ({ awb: it.tracking_number, raw: it.substatus || it.delivery_status || '' }));
  }
  const r = await fetch('https://api.track123.com/gateway/open-api/tk/v2/track/query', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'Track123-Api-Secret': env.TRACKING_API_KEY },
    body: JSON.stringify({ trackNos: awbs }),
    signal: AbortSignal.timeout(12000)
  });
  if (!r.ok) throw new Error('track123 ' + r.status);
  const j = await r.json();
  const items = (j.data && (j.data.accepted || j.data.content)) || [];
  return items.map(it => ({ awb: it.trackNo, raw: it.latestEvent || it.trackStatus || '' }));
}

/** استيراد تتبع J&T — مشتركة بين شاشة الإدارة والإيجنت.
    كل صف ممكن يجيب clientId بتاعه هو (لو المصدر بيفلتر حسب Sender Name)،
    أو يرجع لعميل واحد ثابت جاي من الطلب نفسه */
async function runTrackingImport(env, rows, scope = {}) {
  let matched = 0, collected = 0, signedCount = 0, byRef = 0, returnedCount = 0;
  const unmatched = [];
  const scopeClientId = scope.clientId ? String(scope.clientId) : null;
  const scopeStoreId = scope.storeId ? String(scope.storeId) : null;
  const terminalStates = new Set(['collected', 'returned', 'cancelled']);
  for (const r of rows) {
    const awb = String(r.awb || '').trim();
    const ref = String(r.ref || '').trim();
    if (!awb && !ref) continue;
    const rowClientId = scopeClientId || (r.clientId ? String(r.clientId) : null);

    let o = null;
    if (awb) {
      if (rowClientId && scopeStoreId) {
        o = await env.DB.prepare('SELECT id, state, other_cost, awb, client_id, store_id FROM orders WHERE awb = ? AND client_id = ? AND store_id = ?').bind(awb, rowClientId, scopeStoreId).first();
      } else if (rowClientId) {
        o = await env.DB.prepare('SELECT id, state, other_cost, awb, client_id, store_id FROM orders WHERE awb = ? AND client_id = ?').bind(awb, rowClientId).first();
      } else {
        o = await env.DB.prepare('SELECT id, state, other_cost, awb, client_id, store_id FROM orders WHERE awb = ?').bind(awb).first();
      }
    }

    if (!o && ref && rowClientId) {
      o = scopeStoreId
        ? await env.DB.prepare('SELECT id, state, other_cost, awb, client_id, store_id FROM orders WHERE ref = ? AND client_id = ? AND store_id = ?').bind(ref, rowClientId, scopeStoreId).first()
        : await env.DB.prepare('SELECT id, state, other_cost, awb, client_id, store_id FROM orders WHERE ref = ? AND client_id = ?').bind(ref, rowClientId).first();
      if (o) byRef++;
    }
    if (!o) { unmatched.push(awb || ('طلب ' + ref)); continue; }
    if (terminalStates.has(String(o.state || ''))) continue;

    const st = r.state && ORDER_STATES.includes(r.state) ? r.state : mapJTStatus(r.status);
    const num = v => (v === undefined || v === null || v === '') ? null : Number(v);
    const ship = num(r.shippingCost);
    const other = num(r.otherCost);

    if ((st === 'signed' || st === 'collected') && (ship === null || isNaN(ship))) {
      await env.DB.prepare('UPDATE orders SET state = ?, checkpoint = ?, awb = COALESCE(?, awb) WHERE id = ?')
        .bind('shipped', 'تم الشحن — ناقص سعر الشحن', awb || null, o.id).run();
      matched++;
      continue;
    }
    const finalOther = other !== null && !isNaN(other)
      ? other
      : (o.other_cost === null || o.other_cost === undefined ? 0 : o.other_cost);

    await env.DB.prepare(
      `UPDATE orders SET state = ?, checkpoint = ?, awb = COALESCE(?, awb),
         shipping_cost = COALESCE(?, shipping_cost), other_cost = ?,
         signed_at = ?, collected_at = ?
       WHERE id = ?`
    ).bind(st, r.status || STATE_TEXT[st] || '', awb || null, ship, finalOther,
      (st === 'signed' || st === 'collected') ? (r.date || new Date().toISOString().slice(0, 10)) : null,
      st === 'collected' ? (r.date || new Date().toISOString().slice(0, 10)) : null, o.id).run();
    matched++;
    if (st === 'returned') returnedCount++;
    if (st === 'signed') signedCount++;
    if (st === 'collected') collected++;
  }
  return { matched, collected, signed: signedCount, returned: returnedCount, byRef,
    unmatched: unmatched.slice(0, 50), unmatchedCount: unmatched.length };
}

async function syncShipments(env) {
  const { results } = await env.DB.prepare(
    `SELECT id, awb, state FROM orders
     WHERE awb IS NOT NULL AND state NOT IN ('signed','collected','returned','cancelled') LIMIT 300`
  ).all();
  const open = results || [];
  let changed = 0;
  for (let i = 0; i < open.length; i += 100) {
    const batch = open.slice(i, i + 100);
    let res = [];
    try { res = await fetchTracking(env, batch.map(o => o.awb)); }
    catch (e) { console.error('tracking:', e.message); continue; }
    for (const r of res) {
      const o = batch.find(x => x.awb === r.awb);
      if (!o) continue;
      const st = mapJTStatus(r.raw);
      if (st === o.state) continue;
      await env.DB.prepare('UPDATE orders SET state = ?, checkpoint = ? WHERE id = ?')
        .bind(st, r.raw || STATE_TEXT[st], o.id).run();
      changed++;
    }
  }
  return changed;
}

/* ---------- الصلاحيات ---------- */
/** العميل بياخد بياناته هو بس — الفلترة هنا على السيرفر مش في المتصفح */
/* ---------- الربح والخسارة لكل عميل ----------
   نسبة التسليم: تلقائي = مُسلَّم ÷ (مُسلَّم + مرتجع) من سجل الحالات الفعلي، أو نسبة يدوية يحطها العميل.
   ربح الأوردر = الإيراد − تكلفة المنتج − الشحن − مصاريف تانية − مبلغ الإدارة الثابت (تحدده الإدارة لكل متجر).
   منتظرة = وصلت (signed) ولسه ما اتحصّلتش. محصّلة = اتحصّلت فعلاً (collected).
   متوقعة = أرباح كل الأوردرات المرفوعة (غير الملغاة/المرتجعة) × نسبة التسليم. */
/** تكلفة الشحن المتوقعة لأوردر لسه ما اتسجّلش له تكلفة شحن حقيقية — من إعدادات المتجر */
function estimateShipping(client, gov) {
  if (client.shippingMode === 'byGov') {
    const table = client.shippingByGov || {};
    const g = String(gov || '').trim();
    if (g && table[g] != null) return Number(table[g]) || 0;
    const vals = Object.values(table).map(Number).filter(Number.isFinite);
    return vals.length ? round2(vals.reduce((s, v) => s + v, 0) / vals.length) : 0;
  }
  return Number(client.shippingFixed) || 0;
}

function computeFinance(state, orders, clientId) {
  const client = state.clients.find(c => c.id === clientId);
  if (!client) return null;
  const co = orders.filter(o => o.clientId === clientId);
  const adminFee = Number(client.adminFee) || 0;

  const delivered = co.filter(o => o.state === 'signed' || o.state === 'collected');
  const returned = co.filter(o => o.state === 'returned');
  const collected = co.filter(o => o.state === 'collected');
  const pendingCollection = co.filter(o => o.state === 'signed');
  const nonCancelled = co.filter(o => o.state !== 'cancelled');

  let deliveryRate;
  if (client.deliveryRateMode === 'manual' && client.deliveryRateManual != null) {
    deliveryRate = Math.max(0, Math.min(100, Number(client.deliveryRateManual) || 0));
  } else {
    const finalCount = delivered.length + returned.length;
    deliveryRate = finalCount > 0 ? Math.round((delivered.length / finalCount) * 1000) / 10 : 0;
  }

  const profitOf = o => (Number(o.total) || 0) - (Number(o.productCost) || 0)
    - (Number(o.shippingCost) || 0) - (Number(o.otherCost) || 0) - adminFee;
  /* لأوردرات لسه في الطريق (شحن حقيقي مش متسجّل)، نستخدم تقدير من إعدادات المتجر بدل ما نحسبها صفر */
  const profitOfEstimated = o => (Number(o.total) || 0) - (Number(o.productCost) || 0)
    - (o.shippingCost != null ? Number(o.shippingCost) : estimateShipping(client, o.gov))
    - (Number(o.otherCost) || 0) - adminFee;

  const adSpend = round2(state.entries.filter(e => e.clientId === clientId)
    .reduce((s, e) => s + (Number(e.adSpend) || 0), 0));
  const uploaded = nonCancelled.length;
  const cpaBeforeRate = uploaded > 0 ? round2(adSpend / uploaded) : 0;
  const expectedDelivered = uploaded * (deliveryRate / 100);
  const cpaAfterRate = expectedDelivered > 0 ? round2(adSpend / expectedDelivered) : 0;

  /* الأوردرات "المتوقعة" هي بس اللي لسه مصيرها معلّق — أول ما تتحول لتم التحصيل
     أو مرتجع أو إلغاء، تخرج من الحساب ده خالص (بقى مصيرها معروف، مش متوقع) */
  const pipeline = co.filter(o => !['collected', 'returned', 'cancelled'].includes(o.state));
  const revenueExpected = round2(pipeline.reduce((s, o) => s + (Number(o.total) || 0), 0) * (deliveryRate / 100));
  const profitExpected = round2(pipeline.reduce((s, o) => s + profitOfEstimated(o), 0) * (deliveryRate / 100));
  /* هامش الربح المتوقع = صافي الربح المتوقع ÷ الإيراد المتوقع × ١٠٠ */
  const profitMarginExpectedPct = revenueExpected > 0
    ? Math.round((profitExpected / revenueExpected) * 1000) / 10 : 0;

  const today = new Date().toISOString().slice(0, 10);
  const ordersToday = co.filter(o => String(o.date || '').slice(0, 10) === today).length;

  return {
    deliveryRatePct: deliveryRate, deliveryRateMode: client.deliveryRateMode || 'auto',
    ordersToday, adminFee, adSpend, cpaBeforeRate, cpaAfterRate, revenueExpected,
    profitPending: round2(pendingCollection.reduce((s, o) => s + profitOf(o), 0)),
    revenueCollected: round2(collected.reduce((s, o) => s + (Number(o.total) || 0), 0)),
    profitCollected: round2(collected.reduce((s, o) => s + profitOf(o), 0)),
    profitExpected, profitMarginExpectedPct,
    counts: { delivered: delivered.length, returned: returned.length, collected: collected.length,
      pendingCollection: pendingCollection.length, uploaded }
  };
}

export async function scopeForClient(env, state, orders, clientId) {
  let client = state.clients.find(c => c.id === clientId);
  // Newly created tenants are authoritative in tenant_settings. A concurrent
  // legacy state save must not make their valid accounts fail at /api/state.
  if (!client) {
    const tenant = await env.DB.prepare(
      'SELECT display_name, status, plan, currency FROM tenant_settings WHERE client_id = ?'
    ).bind(clientId).first();
    if (!tenant) return null;
    client = {
      id: clientId, name: tenant.display_name || clientId,
      status: tenant.status || 'active', plan: tenant.plan || 'starter',
      currency: tenant.currency || 'EGP'
    };
  }
  const masked = maskClientSecrets({ clients: [client] }).clients[0];
  delete masked.code;

  const rate = Number(client.taxRate) || 14;
  const entries = state.entries
    .filter(e => e.clientId === clientId)
    .map(e => client.taxEnabled
      ? { ...e, adSpend: Math.round(e.adSpend * (1 + rate / 100) * 100) / 100, adSpendNet: e.adSpend, taxApplied: true, taxRate: rate }
      : { ...e, taxApplied: false });

  return {
    agency: { name: state.agency.name },
    clients: [masked],
    entries,
    funding: state.funding.filter(f => f.clientId === clientId),
    orders: orders.filter(o => o.clientId === clientId)
  };
}

/* ---------- المسارات ---------- */
async function handleApi(request, env, url, path) {
  const secret = env.SESSION_SECRET;
  if (!secret) return json({ error: 'SESSION_SECRET مش متظبط في إعدادات Cloudflare' }, 500);

  /* ---------- استقبال آلي من أنظمة خارجية (OpenClaw / سكريبت) ----------
     بتوكن مستقل مش بجلسة متصفح. التوكن ده صلاحيته محدودة جداً:
     يقرا حسابات الإعلانات، ويكتب مصروف إعلانات. مش أكتر. */
  const ingestToken = (request.headers.get('authorization') || '').replace(/^Bearer\s+/i, '');
  const isIngest = env.INGEST_TOKEN && ingestToken && safeEqual(ingestToken, env.INGEST_TOKEN);

  if (path === '/api/ad-accounts' && request.method === 'GET' && isIngest) {
    const state = await loadState(env);
    return json((state.clients || [])
      .filter(c => c.status === 'active' && c.adAccount)
      .map(c => ({
        clientId: c.id, name: c.name, adAccount: c.adAccount, currency: c.currency,
        /* لو العميل مسطّب توكن Meta خاص بيه، الأجنت يستخدمه بدل التوكن المركزي */
        metaToken: c.metaToken || null
      })));
  }

  /* قايمة خفيفة بكل المتاجر النشطة — للإيجنتات الخارجية.
     senderName بتفيد مطابقة كشوف J&T، adAccount بتفيد مصروف الإعلانات */
  if (path === '/api/clients' && request.method === 'GET' && isIngest) {
    const state = await loadState(env);
    return json((state.clients || [])
      .filter(c => c.status === 'active')
      .map(c => ({
        id: c.id, name: c.name, senderName: c.senderName || '',
        adAccount: c.adAccount || '', currency: c.currency, market: c.market
      })));
  }

  /* كتالوج منتجات متجر معيّن — للإيجنت يطابق بيه اسم المنتج في رسالة العميل */
  if (path === '/api/products' && request.method === 'GET' && isIngest) {
    const cid = url.searchParams.get('clientId');
    if (!cid) return json({ error: 'clientId مطلوب' }, 400);
    return json(await listProducts(env, cid));
  }

  /* استيراد شحنات J&T بالتوكن — للإيجنتات الخارجية. tracking بس، مش orders —
     إنشاء الأوردرات ليها مسار مخصص (wa-order) بتحقق أدق */
  if (path === '/api/orders/bulk' && request.method === 'POST' && isIngest) {
    const b = await request.json().catch(() => ({}));
    if (b.mode !== 'tracking') return json({ error: 'التوكن ده مسموح له بشحنات J&T بس' }, 403);
    const rows = Array.isArray(b.rows) ? b.rows.slice(0, 3000) : [];
    if (!rows.length) return json({ error: 'مفيش صفوف' }, 400);
    const result = await runTrackingImport(env, rows);
    return json({ ok: true, ...result });
  }

  /* تسجيل أوردر جاي من جروب واتساب. بيتحقق من التليفون والمبلغ بصرامة —
     الرسائل الحرة عرضة للأخطاء أكتر من شيت منظم */
  if (path === '/api/wa-order' && request.method === 'POST' && isIngest) {
    const b = await request.json().catch(() => ({}));
    if (!b.clientId) return json({ error: 'محتاجين نعرف المتجر', field: 'clientId' }, 400);

    const state = await loadState(env);
    const client = (state.clients || []).find(c => c.id === b.clientId);
    if (!client || client.status !== 'active') return json({ error: 'المتجر مش موجود أو موقوف' }, 400);

    const name = String(b.name || '').trim();
    if (!name) return json({ error: 'اسم المشتري مطلوب', field: 'name' }, 400);

    const phone = normalizePhone(b.phone);
    if (!phone) {
      return json({
        error: 'رقم التليفون مش صحيح — لازم يبدأ بـ 01 (مصر، 11 رقم) أو 05 (السعودية، 10 أرقام)',
        field: 'phone'
      }, 400);
    }

    const qty = Math.max(1, Number(b.qty) || 1);
    let productRow = null;
    if (b.productId) {
      productRow = await env.DB.prepare('SELECT * FROM products WHERE id = ? AND client_id = ?')
        .bind(b.productId, b.clientId).first();
    }

    let unitPrice = productRow ? Number(productRow.price) || 0 : (Number(b.unitPrice) || 0);
    let total = Number(b.total) || (unitPrice ? unitPrice * qty : 0);
    if (!total || total <= 0) {
      return json({ error: 'محتاجين سعر الأوردر — اختار منتج من الكتالوج أو ابعت المبلغ', field: 'total' }, 400);
    }

    const id = 'WA-' + crypto.randomUUID().slice(0, 8).toUpperCase();
    const order = {
      id, clientId: b.clientId, ref: b.ref || null,
      date: new Date().toISOString().slice(0, 10),
      name, phone, gov: String(b.gov || '').trim(), address: String(b.address || '').trim(),
      product: productRow ? productRow.name : String(b.product || '').trim(),
      productId: productRow ? productRow.id : null,
      unitPrice, qty, total,
      productCost: productRow ? (Number(productRow.cost) || 0) * qty : 0,
      source: 'واتساب', note: String(b.note || '').trim(),
      state: 'pending', checkpoint: STATE_TEXT.pending
    };
    const waOrderState = await loadState(env);
    const waOrderClient = waOrderState.clients.find(c => c.id === b.clientId);
    await insertOrderAndCharge(env, order, waOrderClient && waOrderClient.name);
    return json({ ok: true, id, order });
  }

  /* تعديل أوردر واتساب — بمعرّفه أو بمرجعه (ref) جوه نفس المتجر.
     مسموح بس للأوردرات اللي مصدرها واتساب ولسه في مراحلها الأولى */
  if (path === '/api/wa-order' && request.method === 'PATCH' && isIngest) {
    const b = await request.json().catch(() => ({}));
    let order = null;
    if (b.id) order = await env.DB.prepare('SELECT * FROM orders WHERE id = ?').bind(b.id).first();
    if (!order && b.ref && b.clientId) {
      order = await env.DB.prepare('SELECT * FROM orders WHERE ref = ? AND client_id = ?')
        .bind(b.ref, b.clientId).first();
    }
    if (!order) return json({ error: 'الأوردر مش موجود — محتاجين id أو ref+clientId' }, 404);
    if (order.source !== 'واتساب') return json({ error: 'الأوردر ده مصدره مش واتساب — عدّله من لوحة الإدارة' }, 403);
    if (['collected', 'returned', 'cancelled'].includes(order.state)) {
      return json({ error: `الأوردر خلاص اتقفل (${STATE_TEXT[order.state]}) — كلّم الإدارة لو محتاج تعديل` }, 409);
    }

    const fields = {};
    if (b.name !== undefined) fields.name = String(b.name).trim();
    if (b.phone !== undefined) {
      const p = normalizePhone(b.phone);
      if (!p) return json({ error: 'رقم التليفون مش صحيح', field: 'phone' }, 400);
      fields.phone = p;
    }
    if (b.gov !== undefined) fields.gov = String(b.gov).trim();
    if (b.address !== undefined) fields.address = String(b.address).trim();
    if (b.note !== undefined) fields.note = String(b.note).trim();
    if (b.qty !== undefined) fields.qty = Math.max(1, Number(b.qty) || 1);

    if (b.productId !== undefined) {
      const pr = await env.DB.prepare('SELECT * FROM products WHERE id = ? AND client_id = ?')
        .bind(b.productId, order.client_id).first();
      if (pr) {
        fields.product_id = pr.id; fields.product = pr.name; fields.unit_price = pr.price;
        fields.product_cost = (Number(pr.cost) || 0) * (fields.qty || order.qty);
        if (b.total === undefined) fields.total = Number(pr.price) * (fields.qty || order.qty);
      }
    }
    if (b.total !== undefined) {
      const t = Number(b.total);
      if (!t || t <= 0) return json({ error: 'السعر لازم يكون أكبر من صفر', field: 'total' }, 400);
      fields.total = t;
    }
    if (!Object.keys(fields).length) return json({ error: 'مفيش حاجة اتبعتت للتعديل' }, 400);

    const sets = Object.keys(fields).map(k => `${k} = ?`).join(', ');
    await env.DB.prepare(`UPDATE orders SET ${sets} WHERE id = ?`)
      .bind(...Object.values(fields), order.id).run();
    return json({ ok: true, id: order.id });
  }

  if (path === '/api/wa-groups' && request.method === 'GET' && isIngest) {
    /* للأجنت (OpenClaw) — خريطة Group ID → clientId لكل الجروبات المربوطة والمفعّلة.
       ده البديل الحي لملف wa-groups.json الثابت */
    const state = await loadState(env);
    const groups = {};
    (state.clients || []).forEach(c => {
      if (c.status !== 'active') return;
      (c.whatsappGroups || []).forEach(g => { if (g.groupId) groups[g.groupId] = c.id; });
    });
    return json({ groups });
  }

  /* طابور رسائل الواتساب التلقائية — أجنت OpenClaw بيسحب الرسايل المعلّقة ويبعتها بنفس رقمه المتصل */
  if (path === '/api/whatsapp/outbox' && request.method === 'GET' && isIngest) {
    const { results } = await env.DB.prepare(
      "SELECT id, client_id, order_id, phone, message, kind, created_at FROM whatsapp_outbox WHERE status = 'pending' ORDER BY created_at ASC LIMIT 50"
    ).all();
    return json(results || []);
  }

  const waoSent = path.match(/^\/api\/whatsapp\/outbox\/([^/]+)\/(sent|failed)$/);
  if (waoSent && request.method === 'POST' && isIngest) {
    const [, oid, outcome] = waoSent;
    await env.DB.prepare('UPDATE whatsapp_outbox SET status = ?, sent_at = ? WHERE id = ?')
      .bind(outcome, new Date().toISOString(), decodeURIComponent(oid)).run();
    return json({ ok: true });
  }

  if (path === '/api/ad-spend' && request.method === 'POST') {
    /* بيقبل التوكن أو جلسة عندها صلاحية الإدخال اليومي */
    let allowed = isIngest;
    if (!allowed) {
      const sess = await readSession(request, secret, env);
      if (sess && sess.uid) {
        const u = await env.DB.prepare('SELECT role, status FROM users WHERE id = ?').bind(sess.uid).first();
        allowed = u && u.status === 'active' && permsOf(u.role).includes('entries');
      }
    }
    if (!allowed) return json({ error: 'مش مسموح' }, 403);

    const b = await request.json().catch(() => ({}));
    const date = /^\d{4}-\d{2}-\d{2}$/.test(String(b.date || ''))
      ? b.date : new Date().toISOString().slice(0, 10);
    const rows = Array.isArray(b.entries) ? b.entries
      : (b.clientId || b.adAccount) ? [{ clientId: b.clientId, adAccount: b.adAccount, spend: b.spend }]
      : [];
    if (!rows.length) return json({ error: 'مفيش بيانات' }, 400);

    const state = await loadState(env);
    state.entries = state.entries || [];
    const applied = [], skipped = [];

    for (const r of rows) {
      const spend = Number(r.spend);
      if (!Number.isFinite(spend) || spend < 0) { skipped.push({ ...r, why: 'مبلغ غير صالح' }); continue; }

      /* بندوّر بالعميل أو بحساب الإعلانات — OpenClaw بيعرف حساب الإعلانات بس */
      const client = r.clientId
        ? (state.clients || []).find(c => c.id === r.clientId)
        : (state.clients || []).find(c => String(c.adAccount || '').replace(/^act_/, '')
            === String(r.adAccount || '').replace(/^act_/, ''));
      if (!client) { skipped.push({ ...r, why: 'مالقيناش المتجر' }); continue; }

      if (r.balance !== undefined && Number.isFinite(Number(r.balance))) {
        client.metaBalance = round2(Number(r.balance));
        client.metaBalanceCurrency = r.balanceCurrency || client.currency || '';
        client.metaBalanceAt = new Date().toISOString();
      }

      const existing = state.entries.find(e => e.clientId === client.id && e.date === date);
      if (existing) {
        /* الإدخال اليدوي أولى — ما بنكتبش فوقه إلا لو الطلب صريح */
        if (existing.source === 'manual' && !b.overwrite) {
          skipped.push({ client: client.name, why: 'فيه إدخال يدوي لنفس اليوم' });
          continue;
        }
        existing.adSpend = spend;
        existing.source = 'auto';
        existing.syncedAt = new Date().toISOString();
      } else {
        state.entries.push({
          id: crypto.randomUUID().slice(0, 8), clientId: client.id, date,
          adSpend: spend, orders: 0, source: 'auto', syncedAt: new Date().toISOString()
        });
      }
      applied.push({ client: client.name, spend });
    }

    if (applied.length) await saveState(env, state);
    return json({ ok: true, date, applied, skipped });
  }

  /* أول تشغيل: إنشاء حساب الإدارة — متاح بس لما الجدول يكون فاضي */
  if (path === '/api/setup' && request.method === 'POST') {
    if (await countUsers(env) > 0) return json({ error: 'النظام متظبط بالفعل' }, 403);
    const { email = '', password = '' } = await request.json().catch(() => ({}));
    const mail = String(email).trim().toLowerCase();
    if (!mail.includes('@')) return json({ error: 'اكتب إيميل صحيح' }, 400);
    if (String(password).length < MIN_PASSWORD) {
      return json({ error: `كلمة المرور لازم تكون ${MIN_PASSWORD} حروف على الأقل` }, 400);
    }
    const uid = crypto.randomUUID();
    await env.DB.prepare(
      'INSERT INTO users (id, email, name, password, role, client_id, status, created_at) VALUES (?,?,?,?,?,?,?,?)'
    ).bind(uid, mail, 'الإدارة', await hashPassword(password), 'admin', null, 'active',
      new Date().toISOString()).run();

    const state = await loadState(env);
    state.agency.adminEmail = mail;
    await saveState(env, state);

    const token = await makeSession({ role: 'admin', email: mail, uid }, secret);
    return json({ role: 'admin', email: mail }, 200, {
      'Set-Cookie': `${COOKIE}=${token}; HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age=${WEEK}`
    });
  }

  /* تسجيل الدخول — الإيميل وكلمة المرور بيتطابقوا مع جدول users */
  if (path === '/api/login' && request.method === 'POST') {
    const { email = '', password = '' } = await request.json().catch(() => ({}));
    const mail = String(email).trim().toLowerCase();
    if (!mail || !password) return json({ error: 'اكتب الإيميل وكلمة المرور' }, 400);

    const lockedFor = await checkLock(env, mail);
    if (lockedFor) {
      return json({ error: `الحساب متقفل مؤقتاً. جرّب تاني بعد ${lockedFor} دقيقة.` }, 429);
    }

    const user = await findUserByEmail(env, mail);
    /* بنتحقق من كلمة المرور حتى لو الحساب مش موجود — عشان الرد ياخد نفس الوقت
       وما يبانش من السرعة إن الإيميل ده مسجّل عندنا ولا لأ */
    const ok = user
      ? await verifyPassword(password, user.password)
      : await verifyPassword(password, await hashPassword('__dummy__'));

    if (!user || !ok) {
      const left = await recordFail(env, mail);
      const hint = left > 0 && left <= 2 ? ` فاضل ${left} محاولات قبل القفل.` : '';
      return json({ error: 'الإيميل أو كلمة المرور غير صحيحة.' + hint, code: 'INVALID_CREDENTIALS' }, 401);
    }
    if (user.status !== 'active') return json({ error: 'الحساب موقوف. كلّم فريق كن أونلاين.' }, 403);

    await clearFails(env, mail);
    await env.DB.prepare('UPDATE users SET last_login = ? WHERE id = ?')
      .bind(new Date().toISOString(), user.id).run();

    const payload = user.role === 'client'
      ? { role: 'client', clientId: user.client_id, email: user.email, uid: user.id }
      : { role: 'admin', email: user.email, uid: user.id };
    const token = await makeSession({ ...payload, pwv: await passwordVersion(user.password) }, secret);
    return json(payload, 200, {
      'Set-Cookie': `${COOKIE}=${token}; HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age=${WEEK}`
    });
  }

  if (path === '/api/logout') {
    const current = await readSession(request, secret, env);
    if (current) {
      await env.DB.prepare('INSERT INTO revoked_sessions (token_hash, expires_at) VALUES (?, ?) ON CONFLICT(token_hash) DO NOTHING').bind(current.tokenHash, current.exp).run();
    }
    return json({ ok: true }, 200, { 'Set-Cookie': `${COOKIE}=; HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age=0` });
  }

  const session = await readSession(request, secret, env);
  if (!session) {
    if (path === '/api/me') return json({ role: null, needsSetup: (await countUsers(env)) === 0 });
    return json({ error: 'محتاج تسجّل دخول' }, 401);
  }

  /* بنقرأ الحساب من قاعدة البيانات مع كل طلب — عشان لو غيّرت صلاحياته
     أو أوقفته، يتنفّذ فوراً من غير ما يستنى جلسته تنتهي */
  const user = session.uid
    ? await env.DB.prepare('SELECT * FROM users WHERE id = ?').bind(session.uid).first()
    : await findUserByEmail(env, session.email || '');
  if (!user || user.status !== 'active') {
    return json({ error: 'الحساب مش نشط. سجّل دخول تاني.' }, 401, {
      'Set-Cookie': `${COOKIE}=; HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age=0`
    });
  }
  if (session.pwv && !safeEqual(session.pwv, await passwordVersion(user.password))) {
    if (path === '/api/me') {
      return json({ role: null, needsSetup: false }, 200, {
        'Set-Cookie': `${COOKIE}=; HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age=0`
      });
    }
    return json({ error: 'انتهت صلاحية الجلسة بعد تغيير كلمة المرور. سجّل دخول تاني.' }, 401, {
      'Set-Cookie': `${COOKIE}=; HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age=0`
    });
  }
  const me = {
    role: user.role, clientId: user.client_id, email: user.email,
    name: user.name || '', uid: user.id, perms: permsOf(user.role)
  };
  if (path === '/api/me') {
    const renewed = await renewalCookie(session, secret);
    return renewed ? json(me, 200, { 'Set-Cookie': renewed }) : json(me);
  }
  const activeStoreId = url.searchParams.get('storeId') || request.headers.get('X-Kun-Store-Id') || null;

  /* A staff default client is not itself an authorization boundary.
     For a cross-client state read, require an ACTIVE, explicitly assigned store.
     Keep the legacy strict rule for all other routes and for tenant owners. */
  const requestedClientId = url.searchParams.get('clientId');
  let verifiedCrossClientState = false;
  if (me.clientId) {
    if (requestedClientId && requestedClientId !== me.clientId) {
      const canCheckStore = path === '/api/state' && request.method === 'GET'
        && me.role !== 'admin' && me.role !== 'client' && !!activeStoreId;
      if (!canCheckStore) return json({ error: 'مش مسموح الوصول لبيانات متجر آخر' }, 403);
      const assigned = await env.DB.prepare("SELECT 1 AS allowed FROM user_store_access a JOIN stores s ON s.id=a.store_id AND s.client_id=a.client_id WHERE a.user_id=? AND a.client_id=? AND a.store_id=? AND s.status='active'")
        .bind(me.uid,requestedClientId,activeStoreId).first();
      if (!assigned) return json({ error: 'مش مسموح الوصول لبيانات متجر آخر' }, 403);
      verifiedCrossClientState = true;
    }
    if (['POST','PUT','PATCH','DELETE'].includes(request.method)) {
      const scopedBody = await request.clone().json().catch(() => null);
      if (scopedBody?.clientId && scopedBody.clientId !== me.clientId) {
        return json({ error: 'مش مسموح الوصول لبيانات متجر آخر' }, 403);
      }
    }
  }

  /* قراءة البيانات */
  if (path === '/api/state' && request.method === 'GET') {
    const state = await loadState(env);
    if (isStaff(user)) {
      const stateClientId = verifiedCrossClientState ? requestedClientId : (me.clientId || requestedClientId);
      if (stateClientId) {
        const scoped = await scopeForClient(env, state, await listOrders(env, stateClientId, activeStoreId), stateClientId);
        if (!scoped) return json({ error: 'الحساب مش موجود' }, 404);
        scoped.products = await listProducts(env, stateClientId, activeStoreId);
        scoped.roles = ROLES;
        return json(scoped);
      }
      const masked = maskClientSecrets(state);
      return json({ ...masked, orders: await listOrders(env), products: await listProducts(env), roles: ROLES });
    }
    // slim=1 keeps the payload small for screens that already read orders from
    // /api/orders/page: it skips the orders/customers queries entirely. Omitting the
    // flag keeps the old response byte-for-byte, so older clients are unaffected.
    const slim = new URL(request.url).searchParams.get('slim') === '1';
    const scoped = await scopeForClient(env, state, slim ? [] : await listOrders(env, me.clientId, activeStoreId), me.clientId);
    if (scoped) scoped.products = await listProducts(env, me.clientId, activeStoreId);
    if (scoped && slim) { scoped.orders = []; scoped.customers = []; scoped.slim = true; }
    return scoped ? json(scoped) : json({ error: 'الحساب مش موجود' }, 404);
  }

  /* حفظ البيانات — إدارة المنصة فقط */
  if (path === '/api/state' && request.method === 'PUT') {
    if (!(user.role === 'admin' && !me.clientId && can(user, 'settings'))) {
      return json({ error: 'مش مسموح' }, 403);
    }
    const body = await request.json();
    delete body.orders; delete body.roles; delete body.products;
    (body.clients || []).forEach(c => { delete c.password; delete c.code; });

    const current = await loadState(env);
    preserveUntouchedSecrets(body, current);
    await saveState(env, body);
    return json({ ok: true });
  }

  /* تسجيل أوردر — العميل لحسابه هو، والإدارة لأي حساب */
  if (path === '/api/orders' && request.method === 'POST') {
    const o = await request.json();
    if (user.role === 'client') o.clientId = me.clientId;
    else if (!can(user, 'orders')) return json({ error: 'مش مسموح' }, 403);
    if (!o.clientId || !o.name || !o.phone) return json({ error: 'بيانات ناقصة' }, 400);
    o.storeId = activeStoreId || o.storeId || await defaultStoreId(env, o.clientId);
    o.id = await nextOrderCode(env, o.name);
    o.state = (o.state === 'deferred' && isStaff(user)) ? 'deferred' : 'pending';
    o.checkpoint = STATE_TEXT[o.state] || STATE_TEXT.pending;
    // User-facing manual-order payloads cannot assert provider-issued payment
    // evidence via a forged history event. The server generates the history.
    delete o.history;

    /* لو جالنا كود كوبون، نتحقق منه ونحسب قيمة الخصم تلقائي (مفيش حاجة تتحسب لو الكود مش موجود/منتهي) */
    if (o.couponCode) {
      const code = String(o.couponCode).trim().toUpperCase();
      const coupon = await env.DB.prepare(
        'SELECT type, value, active, expires_at FROM coupons WHERE client_id = ? AND store_id IS ? AND code = ?'
      ).bind(o.clientId, o.storeId || null, code).first();
      const today = new Date().toISOString().slice(0, 10);
      if (coupon && coupon.active && (!coupon.expires_at || coupon.expires_at >= today)) {
        o.couponCode = code;
        if (o.discountAmount === undefined || o.discountAmount === null) {
          o.discountAmount = coupon.type === 'percent'
            ? round2((Number(o.total) || 0) * (Number(coupon.value) || 0) / 100)
            : Number(coupon.value) || 0;
        }
      } else {
        return json({ error: 'كود الكوبون مش صالح أو منتهي' }, 400);
      }
    }

    const manualOrderState = await loadState(env);
    const manualOrderClient = manualOrderState.clients.find(c => c.id === o.clientId);
    await insertOrderAndCharge(env, o, manualOrderClient && manualOrderClient.name);
    return json({ ok: true, order: o });
  }

  /* تعديل حالة أو بوليصة — الإدارة بس */
  const m = path !== '/api/orders/bulk' ? path.match(/^\/api\/orders\/([^/]+)$/) : null;
  if (m) {
    const id = decodeURIComponent(m[1]);
    const isOrderStaff = isStaff(user) && can(user, 'orders');

    if (request.method === 'DELETE') {
      if (!isStaff(user) || !can(user, 'orders_delete')) return json({ error: 'مش مسموح — محتاج صلاحية حذف الأوردرات' }, 403);
      const target = await env.DB.prepare('SELECT client_id,store_id FROM orders WHERE id = ?').bind(id).first();
      if (!target) return json({ error: 'أوردر غير موجود' }, 404);
      if (me.clientId && target.client_id !== me.clientId) return json({ error: 'مش مسموح' }, 403);
      if (activeStoreId && target.store_id !== activeStoreId) return json({ error: 'أوردر غير موجود في هذا الفرع' }, 404);
      await env.DB.prepare('DELETE FROM orders WHERE id = ?').bind(id).run();
      return json({ ok: true });
    }

    if (request.method === 'PATCH') {
      const p = await request.json();
      const cur = await env.DB.prepare(
        `SELECT client_id, store_id, state, awb, shipping_cost, other_cost, signed_at, history, name, phone, defer_until,
                product_id, variant_id, qty, total, restocked, refund_amount, return_type
         FROM orders WHERE id = ?`
      ).bind(id).first();
      if (!cur) return json({ error: 'أوردر غير موجود' }, 404);
      if (me.clientId && cur.client_id !== me.clientId) return json({ error: 'مش مسموح' }, 403);
      if (activeStoreId && cur.store_id !== activeStoreId) return json({ error: 'أوردر غير موجود في هذا الفرع' }, 404);

      /* فريق التخزين/الشحن (confirmed→preparing/shipped) وفريق خدمة العملاء
         (pending↔confirmed↔preparing) — كل واحد مفعّل ليه نطاق مختلف من الإدارة */
      let isInventoryClient = false, isServiceClient = false;
      if (!isOrderStaff) {
        if (user.role !== 'client' || cur.client_id !== me.clientId) return json({ error: 'مش مسموح' }, 403);
        const state = await loadState(env);
        const client = state.clients.find(c => c.id === me.clientId);
        isInventoryClient = !!(client && client.inventoryEnabled);
        isServiceClient = !!(client && client.customerServiceEnabled);
        if (!isInventoryClient && !isServiceClient) return json({ error: 'مش مسموح' }, 403);
      }

      let st = p.state || cur.state;
      if (['collected', 'cancelled'].includes(cur.state) && st !== cur.state) {
        return json({ error: 'لا يمكن تغيير حالة طلب مغلق أو محصّل أو ملغي مباشرة', code: 'ORDER_TERMINAL_STATE_LOCKED' }, 409);
      }
      const awb = p.awb !== undefined ? (p.awb || null) : cur.awb;
      if (p.awb && ['pending','confirmed','preparing'].includes(cur.state) && !p.state) st = 'shipped';

      if (isInventoryClient || isServiceClient) {
        const inventoryOk = isInventoryClient
          && ['confirmed', 'preparing'].includes(cur.state) && ['preparing', 'shipped'].includes(st);
        const serviceOk = isServiceClient
          && ['pending', 'confirmed', 'preparing', 'deferred'].includes(cur.state)
          && ['pending', 'confirmed', 'preparing', 'deferred'].includes(st);
        if (!inventoryOk && !serviceOk) {
          return json({ error: 'الحالة دي برّه الصلاحية المتاحة ليك' }, 403);
        }
      }
      if (!ORDER_STATES.includes(st)) return json({ error: 'حالة غير معروفة' }, 400);

      /* التأجيل لازم يجيله تاريخ رجوع صحيح */
      let deferUntil = cur.defer_until || null;
      if (st === 'deferred') {
        if (!p.deferUntil || !/^\d{4}-\d{2}-\d{2}$/.test(p.deferUntil)) {
          return json({ error: 'حدد تاريخ التأجيل الأول' }, 400);
        }
        deferUntil = p.deferUntil;
      }

      const num = v => (v === undefined || v === null || v === '') ? null : Number(v);
      let ship  = p.shippingCost !== undefined ? num(p.shippingCost) : cur.shipping_cost;
      let other = p.otherCost    !== undefined ? num(p.otherCost)    : cur.other_cost;

      /* التحصيل ما يتسجّلش من غير تكاليفه — وإلا الربح هيطلع أعلى من الحقيقة */
      if (st === 'collected' && (ship === null || other === null || isNaN(ship) || isNaN(other))) {
        return json({ error: 'قبل ما تسجّل التحصيل لازم تحدد سعر الشحن والمصاريف الأخرى', needCosts: true }, 400);
      }

      /* ---------- المرتجعات: نوع المرتجع + قيمة الاسترداد + رجوع المنتج للمخزون تلقائي ---------- */
      let refundAmount = p.refundAmount !== undefined ? num(p.refundAmount) : cur.refund_amount;
      let returnType = p.returnType !== undefined ? (p.returnType || null) : cur.return_type;
      let restocked = !!cur.restocked;
      const enteringReturn = st === 'returned' && cur.state !== 'returned';
      const leavingReturn  = st !== 'returned' && cur.state === 'returned';

      if (enteringReturn) {
        if (!returnType) returnType = 'full';
        if (!['full', 'partial', 'exchange'].includes(returnType)) {
          return json({ error: 'نوع المرتجع لازم يكون: مرتجع كامل، مرتجع جزئي، أو استبدال' }, 400);
        }
        if (returnType === 'partial' && (p.refundAmount === undefined || p.refundAmount === null || p.refundAmount === '')) {
          return json({ error: 'حدد قيمة الاسترداد الجزئي الأول', needRefundAmount: true }, 400);
        }
        if (refundAmount === null || refundAmount === undefined) refundAmount = Number(cur.total) || 0;

        // v129: a carrier/customer return is not sellable stock until the physical unit
        // is scanned and inspected in the Returns section. The unit-tracking disposition
        // endpoint is now the only path that restores stock for new returns.
        restocked = false;
      } else if (leavingReturn) {
        /* تصحيح غلطة: الأوردر كان متسجل مرتجع وبيرجع لحالة تانية — نلغي إضافة المخزون اللي كانت حصلت */
        if (cur.product_id && restocked) {
          if (cur.variant_id) {
            const variant = await env.DB.prepare('SELECT name, stock FROM product_variants WHERE id = ?').bind(cur.variant_id).first();
            if (variant) {
              const qty = Number(cur.qty) || 1;
              const newStock = Math.max(0, (Number(variant.stock) || 0) - qty);
              await env.DB.prepare('UPDATE product_variants SET stock = ? WHERE id = ?').bind(newStock, cur.variant_id).run();
              const prodRow = await env.DB.prepare('SELECT name FROM products WHERE id = ?').bind(cur.product_id).first();
              await env.DB.prepare(
                `INSERT INTO stock_log (id, client_id, store_id, product_id, variant_id, product_name, delta, new_stock, note, supplier_id, supplier_name, created_at, created_by)
                 VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)`
              ).bind('STK-' + crypto.randomUUID().slice(0, 8).toUpperCase(), cur.client_id, cur.store_id || null, cur.product_id, cur.variant_id,
                `${(prodRow && prodRow.name) || ''} — ${variant.name}`, -qty, newStock,
                `إلغاء مرتجع — أوردر ${id} رجع لحالة تانية`, null, null, new Date().toISOString(), user.email || user.role).run();
            }
          } else {
            const prod = await env.DB.prepare('SELECT name, stock FROM products WHERE id = ?').bind(cur.product_id).first();
            if (prod) {
              const qty = Number(cur.qty) || 1;
              const newStock = Math.max(0, (Number(prod.stock) || 0) - qty);
              await env.DB.prepare('UPDATE products SET stock = ? WHERE id = ?').bind(newStock, cur.product_id).run();
              await env.DB.prepare(
                `INSERT INTO stock_log (id, client_id, store_id, product_id, variant_id, product_name, delta, new_stock, note, supplier_id, supplier_name, created_at, created_by)
                 VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)`
              ).bind('STK-' + crypto.randomUUID().slice(0, 8).toUpperCase(), cur.client_id, cur.store_id || null, cur.product_id, null, prod.name, -qty,
                newStock, `إلغاء مرتجع — أوردر ${id} رجع لحالة تانية`, null, null, new Date().toISOString(), user.email || user.role).run();
            }
          }
        }
        restocked = false;
        refundAmount = null;
        returnType = null;
      }

      const stamp = new Date().toISOString().slice(0, 10);
      const collectedAt = st === 'collected' ? (p.collectedAt || stamp) : null;
      const signedAt = (st === 'signed' || st === 'collected')
        ? (p.signedAt || cur.signed_at || stamp) : null;

      const transitionEvent = st !== cur.state ? {
        state: st, at: new Date().toISOString(),
        note: st === 'deferred' ? `مؤجل لحد ${deferUntil}`
          : enteringReturn ? `${returnType === 'exchange' ? 'استبدال' : returnType === 'partial' ? 'مرتجع جزئي' : 'مرتجع كامل'} — استرداد ${refundAmount || 0}`
          : undefined
      } : null;

      await env.DB.prepare(
        `UPDATE orders SET state=?,awb=?,checkpoint=?,shipping_cost=?,other_cost=?,signed_at=?,collected_at=?,
           defer_until=?,refund_amount=?,return_type=?,restocked=?,
           history=CASE WHEN ?=1 THEN json_insert(${safeOrderHistorySql},'$[#]',json(?)) ELSE history END
           WHERE id=? AND client_id=?`
      ).bind(st, awb, STATE_TEXT[st] || '', ship, other, signedAt, collectedAt, deferUntil,
        refundAmount, returnType, restocked ? 1 : 0,
        transitionEvent ? 1 : 0, JSON.stringify(transitionEvent), id,cur.client_id).run();

      /* رسالة "جاري شحن طلبك" لما الأوردر يتحول لـ"جاري الشحن" */
      if (st === 'preparing' && cur.state !== 'preparing') {
        await queueWhatsAppMessage(env, {
          clientId: cur.client_id, storeId: cur.store_id, orderId: id, phone: cur.phone,
          message: shippingMessageFor({ id, name: cur.name, awb }), kind: 'shipping'
        });
      }
      // Preserve the legacy API response without overwriting the durable DB journal.
      const history = parseJsonArr(cur.history);
      if (transitionEvent) history.push(transitionEvent);
      return json({ ok: true, state: st, history, deferUntil, refundAmount, returnType, restocked });
    }
  }

  /* موظف أوردرات، أو عميل مفعّل ليه "خدمة العملاء" وبيتصرف في أوردر بتاعه هو بس.
     لو العميل مشترك في نظام المحفظة وخلص رصيده، بتتقفل أزرار التواصل/واتساب لحد ما يشحن —
     الأوردرات نفسها بتفضل توصل وتتسجّل عادي، القفل ده على "التعامل" بس */
  async function canActOnOrder(env, user, me, clientIdOfOrder) {
    const state = await loadState(env);
    const client = state.clients.find(c => c.id === clientIdOfOrder);
    if (client && Number(client.walletFeePerOrder) > 0 && Number(client.walletBalance || 0) <= 0) {
      return { ok: false, code: 402, reason: 'رصيد محفظة الاشتراك خلص — لازم تشحن رصيد عشان تقدر تتواصل مع العملاء' };
    }
    if (me.clientId && clientIdOfOrder !== me.clientId) return { ok: false, code: 403, reason: 'مش مسموح' };
    if (isStaff(user) && can(user, 'orders')) return { ok: true };
    if (user.role !== 'client' || clientIdOfOrder !== me.clientId) return { ok: false, code: 403, reason: 'مش مسموح' };
    return client && client.customerServiceEnabled
      ? { ok: true } : { ok: false, code: 403, reason: 'مش مسموح' };
  }

  /* محاولات التواصل مع العميل — أقصى ٣ في اليوم و١٠ خلال ٣ أيام */
  const cm = path.match(/^\/api\/orders\/([^/]+)\/contact$/);
  if (cm && request.method === 'POST') {
    const id = decodeURIComponent(cm[1]);
    const cur = await env.DB.prepare('SELECT client_id, store_id, contact_log, history FROM orders WHERE id = ?').bind(id).first();
    if (!cur) return json({ error: 'أوردر غير موجود' }, 404);
    if (activeStoreId && cur.store_id !== activeStoreId) return json({ error: 'أوردر غير موجود في هذا الفرع' }, 404);
    const access = await canActOnOrder(env, user, me, cur.client_id);
    if (!access.ok) return json({ error: access.reason }, access.code);

    const log = parseJsonArr(cur.contact_log);
    const now = new Date();
    const today = now.toISOString().slice(0, 10);
    const threeDaysAgo = new Date(now.getTime() - 3 * 24 * 60 * 60 * 1000);
    const todayCount = log.filter(t => String(t).slice(0, 10) === today).length;
    const last3DaysCount = log.filter(t => new Date(t) >= threeDaysAgo).length;

    if (todayCount >= 3) {
      return json({ error: 'تجاوزت عدد مرات التواصل المسموح بها لهذا اليوم (٣ محاولات)', log }, 429);
    }
    if (last3DaysCount >= 10) {
      return json({ error: 'تجاوزت الحد الأقصى لمحاولات التواصل خلال ٣ أيام (١٠ محاولات)', log }, 429);
    }
    log.push(now.toISOString());
    const history = parseJsonArr(cur.history);
    history.push({ type: 'contact', at: now.toISOString(), by: user.email || user.role });
    await env.DB.prepare(`UPDATE orders SET contact_log=?,
      history=json_insert(${safeOrderHistorySql},'$[#]',json(?))
      WHERE id=? AND client_id=?`)
      .bind(JSON.stringify(log),JSON.stringify(history.at(-1)),id,cur.client_id).run();
    return json({ ok: true, log, history, todayCount: todayCount + 1 });
  }

  /* تسجيل إرسال رسالة واتساب في تاريخ الأوردر */
  const wm = path.match(/^\/api\/orders\/([^/]+)\/whatsapp-log$/);
  if (wm && request.method === 'POST') {
    const id = decodeURIComponent(wm[1]);
    const cur = await env.DB.prepare('SELECT client_id, store_id, history FROM orders WHERE id = ?').bind(id).first();
    if (!cur) return json({ error: 'أوردر غير موجود' }, 404);
    if (activeStoreId && cur.store_id !== activeStoreId) return json({ error: 'أوردر غير موجود في هذا الفرع' }, 404);
    const access = await canActOnOrder(env, user, me, cur.client_id);
    if (!access.ok) return json({ error: access.reason }, access.code);
    const b = await request.json().catch(() => ({}));
    const history = parseJsonArr(cur.history);
    const template = ['confirm', 'shipped', 'review'].includes(b.template) ? b.template : 'other';
    history.push({ type: 'whatsapp', template, at: new Date().toISOString(), by: user.email || user.role });
    await env.DB.prepare(`UPDATE orders SET history=json_insert(${safeOrderHistorySql},'$[#]',json(?))
      WHERE id=? AND client_id=?`)
      .bind(JSON.stringify(history.at(-1)),id,cur.client_id).run();
    return json({ ok: true, history });
  }

  /* أي حد داخل يقدر يغيّر كلمة مروره هو */
  if (path === '/api/change-password' && request.method === 'POST') {
    const { current = '', next = '' } = await request.json().catch(() => ({}));
    if (String(next).length < MIN_PASSWORD) {
      return json({ error: `كلمة المرور الجديدة لازم تكون ${MIN_PASSWORD} حروف على الأقل` }, 400);
    }
    if (!await verifyPassword(current, user.password)) {
      return json({ error: 'كلمة المرور الحالية غير صحيحة' }, 401);
    }
    await env.DB.prepare('UPDATE users SET password = ? WHERE id = ?')
      .bind(await hashPassword(next), user.id).run();
    return json({ ok: true });
  }

  /* إدارة الحسابات — الإدارة بس */
  if (path === '/api/users') {
    if (!can(user, 'users')) return json({ error: 'مش مسموح' }, 403);

    if (request.method === 'GET') {
      const clientId = url.searchParams.get('clientId') || me.clientId || null;
      const { results } = clientId
        ? await env.DB.prepare('SELECT id, email, name, role, client_id, status, last_login FROM users WHERE client_id = ? ORDER BY role, email').bind(clientId).all()
        : await env.DB.prepare('SELECT id, email, name, role, client_id, status, last_login FROM users ORDER BY role, email').all();
      return json((results || []).map(publicUser));
    }

    if (request.method === 'POST') {
      const b = await request.json().catch(() => ({}));
      const mail = String(b.email || '').trim().toLowerCase();
      if (b.role !== undefined && b.role !== null && b.role !== '' && !ROLES[b.role]) {
        return json({ error: 'الدور الوظيفي غير معروف' }, 400);
      }
      const role = b.role ? b.role : 'client';
      const assignedClientId = b.clientId || me.clientId || null;
      if (!mail.includes('@')) return json({ error: 'اكتب إيميل صحيح' }, 400);
      if (role === 'client' && !assignedClientId) return json({ error: 'اختار المتجر أو الحساب أولًا' }, 400);
      if (b.password && String(b.password).length < MIN_PASSWORD) {
        return json({ error: `كلمة المرور لازم تكون ${MIN_PASSWORD} حروف على الأقل` }, 400);
      }

      /* بندوّر بالعميل الأول عشان لو الإيميل اتغيّر نعدّل نفس الحساب مش نعمل جديد */
      let target = (role === 'client' && assignedClientId)
        ? await env.DB.prepare("SELECT * FROM users WHERE client_id = ? AND role = 'client'").bind(assignedClientId).first()
        : (b.id ? await env.DB.prepare('SELECT * FROM users WHERE id = ?').bind(b.id).first() : null);
      if (target && me.clientId && target.client_id !== me.clientId) {
        return json({ error: 'الحساب مش موجود' }, 404);
      }

      const byEmail = await findUserByEmail(env, mail);

      /* الإيميل لو موجود، لازم يكون بتاع نفس صاحب الحساب ونفس الدور —
         من غير الشرط ده كنت تقدر تحوّل حساب إدارة لحساب عميل بالغلط */
      if (!target && byEmail) {
        const sameOwner = (byEmail.client_id || null) === assignedClientId
          && byEmail.role === role;
        if (!sameOwner) return json({ error: 'الإيميل ده مستخدم في حساب تاني' }, 409);
        target = byEmail;
      }
      if (target && byEmail && byEmail.id !== target.id) {
        return json({ error: 'الإيميل ده مستخدم في حساب تاني' }, 409);
      }

      if (target) {
        const pass = b.password ? await hashPassword(b.password) : target.password;
        /* آخر مدير ما ينفعش ينزل من الإدارة — وإلا يتقفل النظام على الكل */
        if (target.role === 'admin' && role !== 'admin') {
          const r = await env.DB.prepare("SELECT COUNT(*) AS n FROM users WHERE role = 'admin'").first();
          if (((r && r.n) || 0) <= 1) return json({ error: 'ما ينفعش تشيل صلاحية آخر مدير' }, 400);
        }
        await env.DB.prepare(
          'UPDATE users SET email = ?, name = ?, password = ?, role = ?, client_id = ?, status = ? WHERE id = ?'
        ).bind(mail, b.name || target.name || '', pass, role,
          assignedClientId,
          b.status || target.status, target.id).run();
        if (b.password) await clearFails(env, mail);
        return json({ ok: true, created: false });
      }

      if (!b.password) return json({ error: 'الحساب جديد — لازم تحدد كلمة مرور' }, 400);
      await env.DB.prepare(
        'INSERT INTO users (id, email, name, password, role, client_id, status, created_at) VALUES (?,?,?,?,?,?,?,?)'
      ).bind(crypto.randomUUID(), mail, b.name || '', await hashPassword(b.password), role,
        assignedClientId, b.status || 'active',
        new Date().toISOString()).run();
      return json({ ok: true, created: true });
    }
  }

  const um = path.match(/^\/api\/users\/([^/]+)$/);
  if (um && can(user, 'users') && request.method === 'DELETE') {
    const id = decodeURIComponent(um[1]);
    const target = await env.DB.prepare('SELECT email, role, client_id FROM users WHERE id = ?').bind(id).first();
    if (!target) return json({ error: 'الحساب مش موجود' }, 404);
    if (me.clientId && target.client_id !== me.clientId) return json({ error: 'الحساب مش موجود' }, 404);
    if (target.role === 'admin') {
      const r = await env.DB.prepare("SELECT COUNT(*) AS n FROM users WHERE role = 'admin'").first();
      if (((r && r.n) || 0) <= 1) return json({ error: 'ما ينفعش تمسح آخر حساب إدارة' }, 400);
    }
    await env.DB.prepare('DELETE FROM users WHERE id = ?').bind(id).run();
    return json({ ok: true });
  }

  /* ---------- منتجات المتجر ---------- */
  if (path === '/api/products') {
    if (request.method === 'GET') {
      return json(await listProducts(env, user.role === 'client' ? me.clientId : url.searchParams.get('clientId'), activeStoreId));
    }
    if (request.method === 'POST') {
      const b = await request.json().catch(() => ({}));
      const clientId = user.role === 'client' ? me.clientId : b.clientId;
      if (!clientId) return json({ error: 'اختار المتجر' }, 400);
      if (user.role !== 'client' && !can(user, 'products')) {
        return json({ error: 'مش مسموح' }, 403);
      }
      /* صاحب المتجر بيدير منتجاته هو بس — الـ clientId اتفرض فوق */
      if (!b.name) return json({ error: 'اسم المنتج مطلوب' }, 400);
      const storeId = activeStoreId || b.storeId || await defaultStoreId(env, clientId);
      const id = b.id || 'P-' + crypto.randomUUID().slice(0, 8).toUpperCase();
      if (b.id) {
        const existingProd = await env.DB.prepare('SELECT client_id, store_id FROM products WHERE id = ?').bind(id).first();
        if (existingProd && String(existingProd.client_id) !== String(clientId)) return json({ error: 'مش مسموح' }, 403);
        if (existingProd && activeStoreId && existingProd.store_id && existingProd.store_id !== activeStoreId) return json({ error: 'المنتج غير موجود في هذا الفرع' }, 404);
      }
      await env.DB.prepare(
        `INSERT INTO products (${PRODUCT_COLS}) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
         ON CONFLICT(id) DO UPDATE SET
           store_id=excluded.store_id, name=excluded.name, sku=excluded.sku, category=excluded.category, price=excluded.price,
           cost=excluded.cost, active=excluded.active,
           stock=excluded.stock, low_stock_threshold=excluded.low_stock_threshold
         WHERE products.client_id = excluded.client_id`
      ).bind(id, clientId, storeId, b.name, b.sku || '', b.category || '', Number(b.price) || 0, Number(b.cost) || 0,
        b.active === false ? 0 : 1, Math.max(0, Number(b.stock) || 0),
        Math.max(0, Number(b.lowStockThreshold) || 5), new Date().toISOString()).run();
      return json({ ok: true, id });
    }
  }

  /* تحديث سريع لكمية المخزون بس — مش محتاج تبعت باقي بيانات المنتج */
  const pstock = path.match(/^\/api\/products\/([^/]+)\/stock$/);
  if (pstock && request.method === 'PATCH') {
    const pid = decodeURIComponent(pstock[1]);
    const row = await env.DB.prepare('SELECT client_id,store_id FROM products WHERE id = ?').bind(pid).first();
    if (!row) return json({ error: 'المنتج مش موجود' }, 404);
    if (me.clientId && row.client_id !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    if (activeStoreId && row.store_id !== activeStoreId) return json({ error: 'المنتج غير موجود في هذا الفرع' }, 404);
    if (user.role !== 'client' && !can(user, 'inventory')) {
      return json({ error: 'مش مسموح' }, 403);
    }
    const b = await request.json().catch(() => ({}));
    const stock = Math.max(0, Number(b.stock) || 0);
    if (b.lowStockThreshold !== undefined) {
      const threshold = Math.max(0, Number(b.lowStockThreshold) || 0);
      await env.DB.prepare('UPDATE products SET stock = ?, low_stock_threshold = ? WHERE id = ?')
        .bind(stock, threshold, pid).run();
      return json({ ok: true, stock, lowStockThreshold: threshold });
    }
    await env.DB.prepare('UPDATE products SET stock = ? WHERE id = ?').bind(stock, pid).run();
    return json({ ok: true, stock });
  }

  /* إضافة كمية جديدة (توريد/تجديد مخزون) — دلتا بتتضاف فوق الرصيد الحالي، ومسجّلة في سجل منفصل
     supplierId اختياري: لو اتبعت بنتحقق إنه لنفس العميل ونسجّل اسمه مع الحركة */
  const pstockAdd = path.match(/^\/api\/products\/([^/]+)\/stock\/add$/);
  if (pstockAdd && request.method === 'POST') {
    const pid = decodeURIComponent(pstockAdd[1]);
    const row = await env.DB.prepare('SELECT client_id, store_id, name, stock FROM products WHERE id = ?').bind(pid).first();
    if (!row) return json({ error: 'المنتج مش موجود' }, 404);
    if (me.clientId && row.client_id !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    if (activeStoreId && row.store_id !== activeStoreId) return json({ error: 'المنتج غير موجود في هذا الفرع' }, 404);
    if (user.role !== 'client' && !can(user, 'inventory')) {
      return json({ error: 'مش مسموح' }, 403);
    }
    const b = await request.json().catch(() => ({}));
    const delta = Number(b.delta);
    if (!delta || delta === 0) return json({ error: 'اكتب كمية أكبر من صفر' }, 400);
    let supplierId = null, supplierName = null;
    if (b.supplierId) {
      const sup = await env.DB.prepare('SELECT client_id, name FROM suppliers WHERE id = ?').bind(b.supplierId).first();
      if (sup && sup.client_id === row.client_id) { supplierId = b.supplierId; supplierName = sup.name; }
    }
    const newStock = Math.max(0, (Number(row.stock) || 0) + delta);
    await env.DB.prepare('UPDATE products SET stock = ? WHERE id = ?').bind(newStock, pid).run();
    await env.DB.prepare(
      `INSERT INTO stock_log (id, client_id, store_id, product_id, variant_id, product_name, delta, new_stock, note, supplier_id, supplier_name, created_at, created_by)
       VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)`
    ).bind('STK-' + crypto.randomUUID().slice(0, 8).toUpperCase(), row.client_id, row.store_id || null, pid, null, row.name, delta,
      newStock, String(b.note || '').trim(), supplierId, supplierName, new Date().toISOString(), me.email || me.role).run();
    return json({ ok: true, stock: newStock });
  }

  /* إضافة كمية لمتغير محدد (لون/مقاس) بدل المنتج العام */
  const varStockAdd = path.match(/^\/api\/variants\/([^/]+)\/stock\/add$/);
  if (varStockAdd && request.method === 'POST') {
    const vid = decodeURIComponent(varStockAdd[1]);
    const row = await env.DB.prepare(
      'SELECT client_id, store_id, product_id, name, stock FROM product_variants WHERE id = ?'
    ).bind(vid).first();
    if (!row) return json({ error: 'المتغير مش موجود' }, 404);
    if (me.clientId && row.client_id !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    if (activeStoreId && row.store_id !== activeStoreId) return json({ error: 'المتغير غير موجود في هذا الفرع' }, 404);
    if (user.role !== 'client' && !can(user, 'inventory')) {
      return json({ error: 'مش مسموح' }, 403);
    }
    const b = await request.json().catch(() => ({}));
    const delta = Number(b.delta);
    if (!delta || delta === 0) return json({ error: 'اكتب كمية أكبر من صفر' }, 400);
    let supplierId = null, supplierName = null;
    if (b.supplierId) {
      const sup = await env.DB.prepare('SELECT client_id, name FROM suppliers WHERE id = ?').bind(b.supplierId).first();
      if (sup && sup.client_id === row.client_id) { supplierId = b.supplierId; supplierName = sup.name; }
    }
    const newStock = Math.max(0, (Number(row.stock) || 0) + delta);
    await env.DB.prepare('UPDATE product_variants SET stock = ? WHERE id = ?').bind(newStock, vid).run();
    const prodRow = await env.DB.prepare('SELECT name FROM products WHERE id = ?').bind(row.product_id).first();
    await env.DB.prepare(
      `INSERT INTO stock_log (id, client_id, store_id, product_id, variant_id, product_name, delta, new_stock, note, supplier_id, supplier_name, created_at, created_by)
       VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)`
    ).bind('STK-' + crypto.randomUUID().slice(0, 8).toUpperCase(), row.client_id, row.store_id || null, row.product_id, vid,
      `${(prodRow && prodRow.name) || ''} — ${row.name}`, delta, newStock, String(b.note || '').trim(),
      supplierId, supplierName, new Date().toISOString(), me.email || me.role).run();
    return json({ ok: true, stock: newStock });
  }

  /* سجل كل إضافات المخزون */
  if (path === '/api/products/stock-log' && request.method === 'GET') {
    const staffAccess = isStaff(user) && can(user, 'inventory');
    const qcid = url.searchParams.get('clientId');
    if (user.role === 'client' && qcid && qcid !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    const targetId = user.role === 'client' ? me.clientId : qcid;
    if (user.role !== 'client' && !staffAccess) return json({ error: 'مش مسموح' }, 403);
    if (!targetId) return json({ error: 'محتاجين clientId' }, 400);
    const { results } = await env.DB.prepare(
      `SELECT id, store_id, product_id, variant_id, product_name, delta, new_stock, note, supplier_id, supplier_name, created_at, created_by
       FROM stock_log WHERE client_id = ? ${activeStoreId ? 'AND store_id = ?' : ''} ORDER BY created_at DESC LIMIT 200`
    ).bind(...(activeStoreId ? [targetId, activeStoreId] : [targetId])).all();
    return json(results || []);
  }

  /* ---------- الموردين ---------- */
  /* كل عميل (متجر) بيدير موردينه هو بس. الفريق يحتاج صلاحية procurement مستقلة. */
  if (path === '/api/suppliers') {
    const staffAccess = isStaff(user) && can(user, 'procurement');
    if (request.method === 'GET') {
      const qcid = url.searchParams.get('clientId');
      if (user.role === 'client' && qcid && qcid !== me.clientId) return json({ error: 'مش مسموح' }, 403);
      const targetId = user.role === 'client' ? me.clientId : qcid;
      if (user.role !== 'client' && !staffAccess) return json({ error: 'مش مسموح' }, 403);
      if (!targetId) return json({ error: 'محتاجين clientId' }, 400);
      const { results } = await env.DB.prepare(
        `SELECT id, store_id, name, phone, note, active, created_at FROM suppliers WHERE client_id = ? ${activeStoreId ? 'AND store_id = ?' : ''} ORDER BY name`
      ).bind(...(activeStoreId ? [targetId, activeStoreId] : [targetId])).all();
      return json(results || []);
    }
    if (request.method === 'POST') {
      const b = await request.json().catch(() => ({}));
      const clientId = user.role === 'client' ? me.clientId : b.clientId;
      if (!clientId) return json({ error: 'اختار المتجر' }, 400);
      if (user.role !== 'client' && !staffAccess) return json({ error: 'مش مسموح' }, 403);
      if (!b.name || !String(b.name).trim()) return json({ error: 'اسم المورد مطلوب' }, 400);
      const storeId = activeStoreId || b.storeId || await defaultStoreId(env, clientId);
      const id = b.id || 'SUP-' + crypto.randomUUID().slice(0, 8).toUpperCase();
      if (b.id) {
        const existingSup = await env.DB.prepare('SELECT client_id, store_id FROM suppliers WHERE id = ?').bind(id).first();
        if (existingSup && String(existingSup.client_id) !== String(clientId)) return json({ error: 'مش مسموح' }, 403);
        if (existingSup && activeStoreId && existingSup.store_id && existingSup.store_id !== activeStoreId) return json({ error: 'المورد غير موجود في هذا الفرع' }, 404);
      }
      await env.DB.prepare(
        `INSERT INTO suppliers (id, client_id, store_id, name, phone, note, active, created_at) VALUES (?,?,?,?,?,?,?,?)
         ON CONFLICT(id) DO UPDATE SET store_id=excluded.store_id,name=excluded.name, phone=excluded.phone, note=excluded.note, active=excluded.active
         WHERE suppliers.client_id = excluded.client_id`
      ).bind(id, clientId, storeId, String(b.name).trim(), String(b.phone || '').trim(), String(b.note || '').trim(),
        b.active === false ? 0 : 1, new Date().toISOString()).run();
      return json({ ok: true, id });
    }
  }

  const sm = path.match(/^\/api\/suppliers\/([^/]+)$/);
  if (sm && request.method === 'DELETE') {
    const sid = decodeURIComponent(sm[1]);
    const row = await env.DB.prepare('SELECT client_id,store_id FROM suppliers WHERE id = ?').bind(sid).first();
    if (!row) return json({ error: 'المورد مش موجود' }, 404);
    if (me.clientId && row.client_id !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    if (activeStoreId && row.store_id !== activeStoreId) return json({ error: 'المورد غير موجود في هذا الفرع' }, 404);
    if (user.role !== 'client' && !can(user, 'procurement')) {
      return json({ error: 'مش مسموح' }, 403);
    }
    await env.DB.prepare('DELETE FROM suppliers WHERE id = ?').bind(sid).run();
    return json({ ok: true });
  }

  /* ---------- العملاء (Customer 360) ----------
     كل عميل (متجر) بيشوف عملاؤه هو بس. الإدارة بتقدر تشوف عملاء أي متجر بصلاحية clients/orders.
     إجمالي المصروف وعدد الأوردرات وتاريخ آخر أوردر بيتحسبوا لايف من جدول orders — مفيش تخزين مكرر ممكن يفرق. */
  async function listCustomersWithStats(env, clientId, storeId = null) {
    const { results } = await env.DB.prepare(
      `SELECT c.id, c.name, c.phone, c.gov, c.address, c.tags, c.note, c.created_at,
              COUNT(o.id) AS total_orders,
              COALESCE(SUM(CASE WHEN o.state NOT IN ('cancelled','returned') THEN o.total ELSE 0 END), 0) AS total_spent,
              MAX(o.date) AS last_order_date
       FROM customers c
       LEFT JOIN orders o ON o.customer_id = c.id AND o.store_id IS c.store_id
       WHERE c.client_id = ? ${storeId ? 'AND c.store_id = ?' : ''}
       GROUP BY c.id
       ORDER BY total_spent DESC`
    ).bind(...(storeId ? [clientId, storeId] : [clientId])).all();
    return (results || []).map(r => ({
      id: r.id, name: r.name, phone: r.phone, gov: r.gov, address: r.address,
      tags: parseJsonArr(r.tags), note: r.note, createdAt: r.created_at,
      totalOrders: r.total_orders || 0, totalSpent: round2(r.total_spent || 0),
      lastOrderDate: r.last_order_date || null
    }));
  }

  if (path === '/api/customers') {
    const staffAccess = isStaff(user) && can(user, 'customers');
    if (request.method === 'GET') {
      const qcid = url.searchParams.get('clientId');
      if (user.role === 'client' && qcid && qcid !== me.clientId) return json({ error: 'مش مسموح' }, 403);
      const targetId = user.role === 'client' ? me.clientId : qcid;
      if (user.role !== 'client' && !staffAccess) return json({ error: 'مش مسموح' }, 403);
      if (!targetId) return json({ error: 'محتاجين clientId' }, 400);
      return json(await listCustomersWithStats(env, targetId, activeStoreId));
    }
  }

  const cmDetail = path.match(/^\/api\/customers\/([^/]+)$/);
  if (cmDetail && request.method === 'GET') {
    const cid = decodeURIComponent(cmDetail[1]);
    const row = await env.DB.prepare(
      'SELECT id, client_id, store_id, name, phone, gov, address, tags, note, created_at FROM customers WHERE id = ?'
    ).bind(cid).first();
    if (!row) return json({ error: 'العميل مش موجود' }, 404);
    if (me.clientId && row.client_id !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    if (activeStoreId && row.store_id !== activeStoreId) return json({ error: 'العميل غير موجود في هذا الفرع' }, 404);
    if (user.role !== 'client' && !isStaff(user)) return json({ error: 'مش مسموح' }, 403);
    if (user.role !== 'client' && !can(user, 'customers')) {
      return json({ error: 'مش مسموح' }, 403);
    }
    const { results } = await env.DB.prepare(
      `SELECT ${ORDER_COLS} FROM orders WHERE customer_id = ? ${activeStoreId ? 'AND store_id = ?' : ''} ORDER BY date DESC LIMIT 500`
    ).bind(...(activeStoreId ? [cid, activeStoreId] : [cid])).all();
    return json({
      id: row.id, name: row.name, phone: row.phone, gov: row.gov, address: row.address,
      tags: parseJsonArr(row.tags), note: row.note, createdAt: row.created_at,
      orders: (results || []).map(rowToOrder)
    });
  }

  if (cmDetail && request.method === 'PATCH') {
    const cid = decodeURIComponent(cmDetail[1]);
    const row = await env.DB.prepare('SELECT client_id,store_id FROM customers WHERE id = ?').bind(cid).first();
    if (!row) return json({ error: 'العميل مش موجود' }, 404);
    if (me.clientId && row.client_id !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    if (activeStoreId && row.store_id !== activeStoreId) return json({ error: 'العميل غير موجود في هذا الفرع' }, 404);
    if (user.role !== 'client' && !can(user, 'customers')) {
      return json({ error: 'مش مسموح' }, 403);
    }
    const b = await request.json().catch(() => ({}));
    const current = await env.DB.prepare('SELECT name, note, tags FROM customers WHERE id = ?').bind(cid).first();
    const name = b.name !== undefined ? String(b.name).trim() : current.name;
    const note = b.note !== undefined ? String(b.note).trim() : current.note;
    const tags = Array.isArray(b.tags) ? JSON.stringify(b.tags.map(String)) : current.tags;
    await env.DB.prepare('UPDATE customers SET name = ?, note = ?, tags = ? WHERE id = ?')
      .bind(name, note, tags, cid).run();
    return json({ ok: true });
  }

  /* ---------- كوبونات الخصم ---------- */
  if (path === '/api/coupons') {
    const staffAccess = isStaff(user) && can(user, 'marketing');
    if (request.method === 'GET') {
      const qcid = url.searchParams.get('clientId');
      if (user.role === 'client' && qcid && qcid !== me.clientId) return json({ error: 'مش مسموح' }, 403);
      const targetId = user.role === 'client' ? me.clientId : qcid;
      if (user.role !== 'client' && !staffAccess) return json({ error: 'مش مسموح' }, 403);
      if (!targetId) return json({ error: 'محتاجين clientId' }, 400);
      const { results } = await env.DB.prepare(
        `SELECT id, store_id, code, type, value, active, expires_at, note, created_at FROM coupons WHERE client_id = ? ${activeStoreId ? 'AND store_id = ?' : ''} ORDER BY created_at DESC`
      ).bind(...(activeStoreId ? [targetId, activeStoreId] : [targetId])).all();
      return json(results || []);
    }
    if (request.method === 'POST') {
      const b = await request.json().catch(() => ({}));
      const clientId = user.role === 'client' ? me.clientId : b.clientId;
      if (!clientId) return json({ error: 'اختار المتجر' }, 400);
      if (user.role !== 'client' && !staffAccess) return json({ error: 'مش مسموح' }, 403);
      const code = String(b.code || '').trim().toUpperCase();
      if (!code) return json({ error: 'كود الكوبون مطلوب' }, 400);
      const type = b.type === 'percent' ? 'percent' : 'fixed';
      const value = Number(b.value) || 0;
      if (value <= 0) return json({ error: 'قيمة الكوبون لازم تكون أكبر من صفر' }, 400);
      if (type === 'percent' && value > 100) return json({ error: 'نسبة الخصم ما تزيدش عن ١٠٠٪' }, 400);
      const storeId = activeStoreId || b.storeId || await defaultStoreId(env, clientId);
      const id = b.id || 'CPN-' + crypto.randomUUID().slice(0, 8).toUpperCase();
      if (b.id) {
        const existingCpn = await env.DB.prepare('SELECT client_id, store_id FROM coupons WHERE id = ?').bind(id).first();
        if (existingCpn && String(existingCpn.client_id) !== String(clientId)) return json({ error: 'مش مسموح' }, 403);
        if (existingCpn && activeStoreId && existingCpn.store_id && existingCpn.store_id !== activeStoreId) return json({ error: 'الكوبون غير موجود في هذا الفرع' }, 404);
      }
      try {
        await env.DB.prepare(
          `INSERT INTO coupons (id, client_id, store_id, code, type, value, active, expires_at, note, created_at) VALUES (?,?,?,?,?,?,?,?,?,?)
           ON CONFLICT(id) DO UPDATE SET store_id=excluded.store_id,code=excluded.code, type=excluded.type, value=excluded.value,
             active=excluded.active, expires_at=excluded.expires_at, note=excluded.note
           WHERE coupons.client_id = excluded.client_id`
        ).bind(id, clientId, storeId, code, type, value, b.active === false ? 0 : 1,
          b.expiresAt || null, String(b.note || '').trim(), new Date().toISOString()).run();
      } catch (e) {
        return json({ error: 'في كوبون بنفس الكود ده موجود بالفعل لنفس المتجر' }, 409);
      }
      return json({ ok: true, id });
    }
  }

  const cpm = path.match(/^\/api\/coupons\/([^/]+)$/);
  if (cpm && request.method === 'DELETE') {
    const cid2 = decodeURIComponent(cpm[1]);
    const row = await env.DB.prepare('SELECT client_id,store_id FROM coupons WHERE id = ?').bind(cid2).first();
    if (!row) return json({ error: 'الكوبون مش موجود' }, 404);
    if (me.clientId && row.client_id !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    if (activeStoreId && row.store_id !== activeStoreId) return json({ error: 'الكوبون غير موجود في هذا الفرع' }, 404);
    if (user.role !== 'client' && !can(user, 'marketing')) {
      return json({ error: 'مش مسموح' }, 403);
    }
    await env.DB.prepare('DELETE FROM coupons WHERE id = ?').bind(cid2).run();
    return json({ ok: true });
  }

  const pm = path.match(/^\/api\/products\/([^/]+)$/);
  if (pm && request.method === 'DELETE') {
    const pid = decodeURIComponent(pm[1]);
    const row = await env.DB.prepare('SELECT client_id,store_id FROM products WHERE id = ?').bind(pid).first();
    if (!row) return json({ error: 'المنتج مش موجود' }, 404);
    if (me.clientId && row.client_id !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    if (activeStoreId && row.store_id !== activeStoreId) return json({ error: 'المنتج غير موجود في هذا الفرع' }, 404);
    if (user.role !== 'client' && !can(user, 'products')) return json({ error: 'مش مسموح' }, 403);
    await env.DB.prepare('DELETE FROM product_variants WHERE product_id = ?').bind(pid).run();
    await env.DB.prepare('DELETE FROM products WHERE id = ?').bind(pid).run();
    return json({ ok: true });
  }

  /* ---------- متغيرات المنتج (لون/مقاس) ---------- */
  const pv = path.match(/^\/api\/products\/([^/]+)\/variants$/);
  if (pv) {
    const pid = decodeURIComponent(pv[1]);
    const prod = await env.DB.prepare('SELECT client_id,store_id FROM products WHERE id = ?').bind(pid).first();
    if (!prod) return json({ error: 'المنتج مش موجود' }, 404);
    if (me.clientId && prod.client_id !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    if (activeStoreId && prod.store_id !== activeStoreId) return json({ error: 'المنتج غير موجود في هذا الفرع' }, 404);
    if (user.role !== 'client' && !can(user, 'products')) {
      return json({ error: 'مش مسموح' }, 403);
    }
    if (request.method === 'GET') {
      const { results } = await env.DB.prepare(
        'SELECT id, product_id, store_id, name, sku, stock, price, active FROM product_variants WHERE product_id = ? ORDER BY name'
      ).bind(pid).all();
      return json((results || []).map(rowToVariant));
    }
    if (request.method === 'POST') {
      const b = await request.json().catch(() => ({}));
      if (!b.name || !String(b.name).trim()) return json({ error: 'اسم المتغير مطلوب (مثلاً: أحمر — مقاس L)' }, 400);
      const id = b.id || 'VAR-' + crypto.randomUUID().slice(0, 8).toUpperCase();
      if (b.id) {
        const existingVar = await env.DB.prepare('SELECT client_id, product_id FROM product_variants WHERE id = ?').bind(id).first();
        if (existingVar && (String(existingVar.client_id) !== String(prod.client_id) || String(existingVar.product_id) !== String(pid))) {
          return json({ error: 'مش مسموح' }, 403);
        }
      }
      await env.DB.prepare(
        `INSERT INTO product_variants (id, product_id, client_id, store_id, name, sku, stock, price, active, created_at) VALUES (?,?,?,?,?,?,?,?,?,?)
         ON CONFLICT(id) DO UPDATE SET store_id=excluded.store_id,name=excluded.name, sku=excluded.sku, stock=excluded.stock,
           price=excluded.price, active=excluded.active
         WHERE product_variants.client_id = excluded.client_id AND product_variants.product_id = excluded.product_id`
      ).bind(id, pid, prod.client_id, prod.store_id || null, String(b.name).trim(), b.sku || '',
        Math.max(0, Number(b.stock) || 0), b.price !== undefined && b.price !== null && b.price !== '' ? Number(b.price) : null,
        b.active === false ? 0 : 1, new Date().toISOString()).run();
      return json({ ok: true, id });
    }
  }

  const vm = path.match(/^\/api\/variants\/([^/]+)$/);
  if (vm && request.method === 'DELETE') {
    const vid = decodeURIComponent(vm[1]);
    const row = await env.DB.prepare('SELECT client_id,store_id FROM product_variants WHERE id = ?').bind(vid).first();
    if (!row) return json({ error: 'المتغير مش موجود' }, 404);
    if (me.clientId && row.client_id !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    if (activeStoreId && row.store_id !== activeStoreId) return json({ error: 'المتغير غير موجود في هذا الفرع' }, 404);
    if (user.role !== 'client' && !can(user, 'products')) {
      return json({ error: 'مش مسموح' }, 403);
    }
    await env.DB.prepare('DELETE FROM product_variants WHERE id = ?').bind(vid).run();
    return json({ ok: true });
  }

  /* ---------- التوكن والـ API (Meta + إيزي أوردرز) + ضريبة الـ 14% + ربط الإيميل ----------
     العميل بيدير بياناته هو بس. الإدارة بتدير أي عميل بصلاحية 'clients' أو 'settings'.
     التوكنز بترجع Set:true/false + آخر ٤ حروف بس — أبداً القيمة الكاملة */
  function integrationsView(c) {
    const masked = maskClientSecrets({ clients: [c] }).clients[0];
    return {
      clientId: c.id,
      metaAdAccountId: c.adAccount || '',
      metaTokenSet: masked.metaTokenSet, metaTokenTail: masked.metaTokenTail || '',
      metaBalance: c.metaBalance != null ? c.metaBalance : null,
      metaBalanceCurrency: c.metaBalanceCurrency || '',
      metaBalanceAt: c.metaBalanceAt || null,
      taxEnabled: !!c.taxEnabled, taxRate: Number(c.taxRate) || 14,
      easyOrdersStoreId: c.storeId || '',
      easyOrdersTokenSet: masked.easyOrdersTokenSet, easyOrdersTokenTail: masked.easyOrdersTokenTail || '',
      deliveryRateMode: c.deliveryRateMode || 'auto',
      deliveryRateManual: c.deliveryRateManual != null ? c.deliveryRateManual : null,
      adminFee: Number(c.adminFee) || 0,
      shippingMode: c.shippingMode === 'byGov' ? 'byGov' : 'fixed',
      inventoryEnabled: !!c.inventoryEnabled,
      walletBalance: round2(Number(c.walletBalance) || 0),
      walletFeePerOrder: Number(c.walletFeePerOrder) || 0,
      customerServiceEnabled: !!c.customerServiceEnabled,
      shippingFixed: Number(c.shippingFixed) || 0,
      shippingByGov: c.shippingByGov && typeof c.shippingByGov === 'object' ? c.shippingByGov : {},
      email: {
        enabled: !!c.emailEnabled, host: c.emailHost || '', port: c.emailPort || '',
        secure: c.emailSecure !== false, user: c.emailUser || '',
        passwordSet: masked.emailPasswordSet, passwordTail: masked.emailPasswordTail || ''
      }
    };
  }

  if (path === '/api/integrations') {
    const staffAccess = isStaff(user) && (can(user, 'clients') || can(user, 'settings'));
    let bodyForPut = null;
    if (request.method === 'PUT') bodyForPut = await request.json().catch(() => ({}));
    const qcid = url.searchParams.get('clientId') || (bodyForPut && bodyForPut.clientId) || null;
    if (user.role === 'client' && qcid && qcid !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    const targetId = user.role === 'client' ? me.clientId : qcid;
    if (user.role !== 'client' && !staffAccess) return json({ error: 'مش مسموح' }, 403);
    if (!targetId) return json({ error: 'محتاجين clientId' }, 400);

    const state = await loadState(env);
    const client = state.clients.find(c => c.id === targetId);
    if (!client) return json({ error: 'العميل مش موجود' }, 404);

    if (request.method === 'GET') return json(integrationsView(client));

    if (request.method === 'PUT') {
      const b = bodyForPut || {};
      if (b.metaAdAccountId !== undefined) client.adAccount = String(b.metaAdAccountId).trim();
      if (b.metaToken !== undefined) {
        if (String(b.metaToken).trim() === '') delete client.metaToken;
        else client.metaToken = String(b.metaToken).trim();
      }
      if (b.easyOrdersStoreId !== undefined) client.storeId = String(b.easyOrdersStoreId).trim();
      if (b.easyOrdersToken !== undefined) {
        if (String(b.easyOrdersToken).trim() === '') delete client.easyOrdersToken;
        else client.easyOrdersToken = String(b.easyOrdersToken).trim();
      }
      if (b.taxEnabled !== undefined) client.taxEnabled = !!b.taxEnabled;
      if (b.taxRate !== undefined) {
        const r = Number(b.taxRate);
        client.taxRate = Number.isFinite(r) ? Math.max(0, Math.min(100, r)) : 14;
      }
      if (b.deliveryRateMode !== undefined) client.deliveryRateMode = b.deliveryRateMode === 'manual' ? 'manual' : 'auto';
      if (b.deliveryRateManual !== undefined) {
        const r = Number(b.deliveryRateManual);
        client.deliveryRateManual = Number.isFinite(r) ? Math.max(0, Math.min(100, r)) : null;
      }
      if (b.adminFee !== undefined && isStaff(user)) {
        const f = Number(b.adminFee);
        client.adminFee = Number.isFinite(f) ? Math.max(0, f) : 0;
      }
      if (b.inventoryEnabled !== undefined && isStaff(user)) {
        client.inventoryEnabled = !!b.inventoryEnabled;
      }
      if (b.customerServiceEnabled !== undefined && isStaff(user)) {
        client.customerServiceEnabled = !!b.customerServiceEnabled;
      }
      if (b.walletFeePerOrder !== undefined && isStaff(user)) {
        const f = Number(b.walletFeePerOrder);
        client.walletFeePerOrder = Number.isFinite(f) ? Math.max(0, f) : 0;
      }
      if (b.shippingMode !== undefined) client.shippingMode = b.shippingMode === 'byGov' ? 'byGov' : 'fixed';
      if (b.shippingFixed !== undefined) {
        const f = Number(b.shippingFixed);
        client.shippingFixed = Number.isFinite(f) ? Math.max(0, f) : 0;
      }
      if (b.shippingByGov !== undefined && b.shippingByGov && typeof b.shippingByGov === 'object') {
        const clean = {};
        for (const [gov, rate] of Object.entries(b.shippingByGov)) {
          const r = Number(rate);
          if (String(gov).trim() && Number.isFinite(r)) clean[String(gov).trim()] = Math.max(0, r);
        }
        client.shippingByGov = clean;
      }
      if (b.emailEnabled !== undefined) client.emailEnabled = !!b.emailEnabled;
      if (b.emailHost !== undefined) client.emailHost = String(b.emailHost).trim();
      if (b.emailPort !== undefined) client.emailPort = String(b.emailPort).trim();
      if (b.emailSecure !== undefined) client.emailSecure = !!b.emailSecure;
      if (b.emailUser !== undefined) client.emailUser = String(b.emailUser).trim();
      if (b.emailPassword !== undefined) {
        if (String(b.emailPassword).trim() === '') delete client.emailPassword;
        else client.emailPassword = String(b.emailPassword).trim();
      }
      await saveState(env, state);
      return json({ ok: true, ...integrationsView(client) });
    }
  }

  /* ---------- ربط الواتساب — جروبات إضافية تحت رقم الإيجنسي، بدون حد أقصى ----------
     كل جروب بيتحط له label من العميل (أو الإدارة)، والإدارة/الأجنت هو اللي بيحط
     الـ Group ID الحقيقي (لازم وصول لواتساب المتصل عشان يجيبه) */
  const waGroupsOf = c => c.whatsappGroups || [];

  if (path === '/api/wa-groups') {
    const staffAccess = isStaff(user) && can(user, 'clients');
    const state = await loadState(env);

    if (request.method === 'GET') {
      if (user.role === 'client') {
        const client = state.clients.find(c => c.id === me.clientId);
        return json(client ? waGroupsOf(client) : []);
      }
      if (!staffAccess) return json({ error: 'مش مسموح' }, 403);
      const cid = url.searchParams.get('clientId');
      if (cid) {
        const client = state.clients.find(c => c.id === cid);
        return json(client ? waGroupsOf(client) : []);
      }
      /* بدون clientId: كل الجروبات لكل العملاء — لشاشة الإدارة العامة */
      return json(state.clients.map(c => ({ clientId: c.id, name: c.name, groups: waGroupsOf(c) })));
    }

    if (request.method === 'POST') {
      const b = await request.json().catch(() => ({}));
      const targetId = user.role === 'client' ? me.clientId : b.clientId;
      if (user.role !== 'client' && !staffAccess) return json({ error: 'مش مسموح' }, 403);
      if (!targetId) return json({ error: 'محتاجين clientId' }, 400);
      const client = state.clients.find(c => c.id === targetId);
      if (!client) return json({ error: 'العميل مش موجود' }, 404);
      const label = String(b.label || '').trim();
      if (!label) return json({ error: 'اكتب اسم/وصف الجروب' }, 400);
      const groupId = (isStaff(user) && b.groupId) ? String(b.groupId).trim() : null;
      const entry = {
        id: crypto.randomUUID().slice(0, 8), label, groupId,
        status: groupId ? 'linked' : 'pending', requestedAt: new Date().toISOString()
      };
      client.whatsappGroups = [...waGroupsOf(client), entry];
      await saveState(env, state);
      return json({ ok: true, entry });
    }
  }

  const wgm = path.match(/^\/api\/wa-groups\/([^/]+)$/);
  if (wgm) {
    const gid = decodeURIComponent(wgm[1]);
    const state = await loadState(env);
    const client = user.role === 'client'
      ? state.clients.find(c => c.id === me.clientId)
      : state.clients.find(c => waGroupsOf(c).some(g => g.id === gid));
    if (!client) return json({ error: 'مش موجود' }, 404);
    if (user.role !== 'client' && !(isStaff(user) && can(user, 'clients'))) {
      return json({ error: 'مش مسموح' }, 403);
    }
    const entry = waGroupsOf(client).find(g => g.id === gid);
    if (!entry) return json({ error: 'الجروب مش موجود' }, 404);

    if (request.method === 'PATCH') {
      if (!isStaff(user)) return json({ error: 'الإدارة بس اللي بتحط Group ID' }, 403);
      const b = await request.json().catch(() => ({}));
      if (b.groupId !== undefined) { entry.groupId = String(b.groupId).trim() || null; entry.status = entry.groupId ? 'linked' : 'pending'; }
      if (b.label !== undefined) entry.label = String(b.label).trim() || entry.label;
      await saveState(env, state);
      return json({ ok: true, entry });
    }
    if (request.method === 'DELETE') {
      client.whatsappGroups = waGroupsOf(client).filter(g => g.id !== gid);
      await saveState(env, state);
      return json({ ok: true });
    }
  }

  /* ---------- الربح والخسارة + إيداعات فيسبوك ---------- */
  if (path === '/api/finance' && request.method === 'GET') {
    const staffAccess = isStaff(user) && (can(user, 'clients') || can(user, 'finance'));
    const qcid = url.searchParams.get('clientId');
    if (user.role === 'client' && qcid && qcid !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    const targetId = user.role === 'client' ? me.clientId : qcid;
    if (user.role !== 'client' && !staffAccess) return json({ error: 'مش مسموح' }, 403);
    if (!targetId) return json({ error: 'محتاجين clientId' }, 400);
    const state = await loadState(env);
    const fin = computeFinance(state, await listOrders(env, targetId, activeStoreId), targetId);
    if (!fin) return json({ error: 'العميل مش موجود' }, 404);
    return json(fin);
  }

  /* تحليلات وتوصيات — محرك قواعد ذكي (مش استدعاء AI خارجي)، بيحلل أرقام العميل الحقيقية */
  function generateInsights({ last30ConfPct, last30DelPct, month, lowStockCount, walletEnabled, walletBalance }) {
    const tips = [];
    if (month.newOrders >= 5) {
      if (last30DelPct > 0 && last30DelPct < 60) {
        tips.push({ type: 'warning', text: `نسبة التوصيل آخر ٣٠ يوم ${last30DelPct}% — أقل من المتوسط الصحي (٦٠٪+). راجع سياسة تأكيد الأوردرات وجودة عناوين الشحن.` });
      } else if (last30DelPct >= 80) {
        tips.push({ type: 'success', text: `نسبة التوصيل ممتازة (${last30DelPct}%) — استمر على نفس الأداء.` });
      }
      if (last30ConfPct > 0 && last30ConfPct < 50) {
        tips.push({ type: 'warning', text: `نسبة التأكيد آخر ٣٠ يوم ${last30ConfPct}% بس — جرب تزود محاولات التواصل أو تراجع سرعة الرد على العملاء.` });
      }
    }
    if (month.newOrders > 0) {
      const returnRate = Math.round((month.returned / month.newOrders) * 1000) / 10;
      if (returnRate > 15) {
        tips.push({ type: 'warning', text: `نسبة المرتجع الشهر ده ${returnRate}% — راجع وصف المنتج والصور، أو جودة التغليف.` });
      }
    }
    if (month.profitMarginPct !== undefined && month.collected && month.collected.amount > 0) {
      if (month.profitMarginPct < 0) {
        tips.push({ type: 'danger', text: `هامش الربح الشهري سالب (${month.profitMarginPct}%) — المصاريف أعلى من الإيراد المحصّل، محتاج مراجعة عاجلة للتكاليف أو الأسعار.` });
      } else if (month.profitMarginPct < 10) {
        tips.push({ type: 'warning', text: `هامش الربح الشهري منخفض (${month.profitMarginPct}%) — راجع تكلفة الإعلانات أو سعر المنتج.` });
      }
    }
    if (month.adSpend > 0 && month.newOrders > 0) {
      const cppRatio = month.cpp / (month.collected.amount / Math.max(month.collected.count, 1) || month.cpp || 1);
      if (month.collected.count > 0 && cppRatio > 0.4) {
        tips.push({ type: 'warning', text: `تكلفة الطلب (${money2(month.cpp)} ج.م) مرتفعة نسبة لمتوسط قيمة الأوردر — راجع استهداف الإعلانات.` });
      }
    }
    if (lowStockCount > 0) {
      tips.push({ type: 'warning', text: `${lowStockCount} منتج قرب يخلص من المخزون — جهّز طلب تجديد قبل ما يوقف البيع.` });
    }
    if (walletEnabled && walletBalance <= 0) {
      tips.push({ type: 'danger', text: 'رصيد محفظة الاشتراك خلص — التواصل مع العملاء عبر النظام متوقف لحد ما تشحن رصيد.' });
    } else if (walletEnabled && walletBalance > 0 && walletBalance < 100) {
      tips.push({ type: 'warning', text: `رصيد المحفظة قرب يخلص (${money2(walletBalance)} ج.م متبقي) — جهّز شحنة جديدة.` });
    }
    if (!tips.length) {
      tips.push({ type: 'success', text: 'الأرقام مستقرة دلوقتي، مفيش تنبيهات محتاجة انتباه فوري.' });
    }
    return tips;
  }
  const money2 = n => Math.round((Number(n) || 0) * 100) / 100;

  /* ---------- أداء يوم/شهر معيّن — لوحة "أداء النهارده" مع مؤشر التاريخ ----------
     الأوردرات الجديدة بتتحسب بتاريخ الإنشاء (o.date). الأحداث (تحصيل/مرتجع/إلغاء)
     بتتحسب بتاريخ حدوثها الفعلي من سجل التاريخ (history) — مش تاريخ إنشاء الأوردر،
     عشان أوردر اتسجّل الأسبوع اللي فات ولسه اتحصّل النهارده يدخل في أرقام النهارده. */
  async function dayBreakdown(env, state, orders, clientId, storeId, from, to) {
    const client = state.clients.find(c => c.id === clientId);
    const adminFee = Number(client && client.adminFee) || 0;
    const co = orders.filter(o => o.clientId === clientId);
    const inRange = d => d >= from && d <= to;
    const newOrders = co.filter(o => inRange(String(o.date || '').slice(0, 10)));

    const byState = {};
    ORDER_STATES.forEach(s => { byState[s] = newOrders.filter(o => o.state === s).length; });

    const eventOn = st => co.filter(o => (o.history || []).some(h =>
      h.state === st && inRange(String(h.at || '').slice(0, 10))));
    const collectedEv = eventOn('collected');
    const returnedEv = eventOn('returned');
    const cancelledEv = eventOn('cancelled');

    const adSpend = round2((state.entries || [])
      .filter(e => e.clientId === clientId && inRange(String(e.date || '').slice(0, 10)))
      .reduce((s, e) => s + (Number(e.adSpend) || 0), 0));

    const { results: txRows } = await env.DB.prepare(
      `SELECT amount FROM transactions WHERE client_id = ? ${storeId ? 'AND store_id = ?' : ''} AND type = 'expense' AND date >= ? AND date <= ?`
    ).bind(...(storeId ? [clientId, storeId, from, to] : [clientId, from, to])).all();
    const otherExpense = round2((txRows || []).reduce((s, t) => s + (Number(t.amount) || 0), 0));

    /* صافي الربح الحقيقي للفترة: إيراد الأوردرات المحصّلة فيها ناقص تكلفة كل أوردر
       (منتج + شحن + مصاريف أخرى + المبلغ الثابت)، ناقص مصاريف الإعلانات والمصاريف العامة للفترة */
    const collectedRevenue = round2(collectedEv.reduce((s, o) => s + (Number(o.total) || 0), 0));
    const collectedCosts = round2(collectedEv.reduce((s, o) =>
      s + (Number(o.productCost) || 0) + (Number(o.shippingCost) || 0) + (Number(o.otherCost) || 0) + adminFee, 0));
    const netProfit = round2(collectedRevenue - collectedCosts - adSpend - otherExpense);
    const profitMarginPct = collectedRevenue > 0 ? Math.round((netProfit / collectedRevenue) * 1000) / 10 : 0;

    return {
      from, to,
      newOrders: newOrders.length, byState,
      adSpend, otherExpense, cpp: newOrders.length ? round2(adSpend / newOrders.length) : 0,
      collected: { count: collectedEv.length, amount: collectedRevenue },
      returned: returnedEv.length, cancelled: cancelledEv.length,
      netProfit, profitMarginPct
    };
  }

  if (path === '/api/performance' && request.method === 'GET') {
    const staffAccess = isStaff(user) && can(user, 'clients');
    const qcid = url.searchParams.get('clientId');
    if (user.role === 'client' && qcid && qcid !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    const targetId = user.role === 'client' ? me.clientId : qcid;
    if (user.role !== 'client' && !staffAccess) return json({ error: 'مش مسموح' }, 403);
    if (!targetId) return json({ error: 'محتاجين clientId' }, 400);

    const state = await loadState(env);
    const client = state.clients.find(c => c.id === targetId);
    if (!client) return json({ error: 'العميل مش موجود' }, 404);
    const orders = await listOrders(env, targetId, activeStoreId);

    const dateParam = /^\d{4}-\d{2}-\d{2}$/.test(url.searchParams.get('date') || '')
      ? url.searchParams.get('date') : new Date().toISOString().slice(0, 10);
    const [y, m] = dateParam.split('-').map(Number);
    const isDate = s => /^\d{4}-\d{2}-\d{2}$/.test(s || '');
    const pFrom = url.searchParams.get('periodFrom'), pTo = url.searchParams.get('periodTo');
    const monthStart = isDate(pFrom) ? pFrom : `${y}-${String(m).padStart(2, '0')}-01`;
    const monthEnd = isDate(pTo) ? pTo : new Date(y, m, 0).toISOString().slice(0, 10);
    const last30Start = new Date(new Date(dateParam).getTime() - 29 * 86400000).toISOString().slice(0, 10);

    const today = await dayBreakdown(env, state, orders, targetId, activeStoreId, dateParam, dateParam);
    const month = await dayBreakdown(env, state, orders, targetId, activeStoreId, monthStart, monthEnd);

    const last30Orders = orders.filter(o => {
      const d = String(o.date || '').slice(0, 10);
      return d >= last30Start && d <= dateParam;
    });
    const l30NonCancelled = last30Orders.filter(o => o.state !== 'cancelled');
    const l30Confirmed = l30NonCancelled.filter(o => o.state !== 'pending');
    const l30Delivered = last30Orders.filter(o => o.state === 'signed' || o.state === 'collected');
    const l30Returned = last30Orders.filter(o => o.state === 'returned');
    const l30Final = l30Delivered.length + l30Returned.length;

    const fin = computeFinance(state, orders, targetId);

    const { results: lowStockRows } = await env.DB.prepare(
      `SELECT COUNT(*) AS n FROM products WHERE client_id = ? ${activeStoreId ? 'AND store_id = ?' : ''} AND active = 1 AND stock <= low_stock_threshold`
    ).bind(...(activeStoreId ? [targetId, activeStoreId] : [targetId])).all();
    const lowStockCount = (lowStockRows && lowStockRows[0] && lowStockRows[0].n) || 0;

    const last30ConfPct = l30NonCancelled.length ? Math.round((l30Confirmed.length / l30NonCancelled.length) * 1000) / 10 : 0;
    const last30DelPct = l30Final ? Math.round((l30Delivered.length / l30Final) * 1000) / 10 : 0;
    const insights = generateInsights({
      last30ConfPct, last30DelPct, month, lowStockCount,
      walletEnabled: Number(client.walletFeePerOrder) > 0,
      walletBalance: Number(client.walletBalance) || 0
    });

    return json({
      date: dateParam, today, month,
      last30ConfirmationRatePct: last30ConfPct,
      last30DeliveryRatePct: last30DelPct,
      profitExpected: fin.profitExpected, revenueExpected: fin.revenueExpected,
      profitMarginExpectedPct: fin.profitMarginExpectedPct,
      profitCollected: fin.profitCollected,
      shippingMode: client.shippingMode === 'byGov' ? 'byGov' : 'fixed',
      metaBalance: client.metaBalance != null ? client.metaBalance : null,
      metaBalanceCurrency: client.metaBalanceCurrency || '',
      metaBalanceAt: client.metaBalanceAt || null,
      insights
    });
  }

  if (path === '/api/deposits') {
    const staffAccess = isStaff(user) && can(user, 'clients');
    const state = await loadState(env);
    state.deposits = state.deposits || [];

    if (request.method === 'GET') {
      if (user.role === 'client') {
        const qcid = url.searchParams.get('clientId');
        if (qcid && qcid !== me.clientId) return json({ error: 'مش مسموح' }, 403);
        return json(state.deposits.filter(d => d.clientId === me.clientId));
      }
      if (!staffAccess) return json({ error: 'مش مسموح' }, 403);
      const cid = url.searchParams.get('clientId');
      return json(cid ? state.deposits.filter(d => d.clientId === cid) : state.deposits);
    }

    if (request.method === 'POST') {
      const b = await request.json().catch(() => ({}));
      const targetId = user.role === 'client' ? me.clientId : b.clientId;
      if (user.role !== 'client' && !staffAccess) return json({ error: 'مش مسموح' }, 403);
      if (!targetId) return json({ error: 'محتاجين clientId' }, 400);
      const amount = Number(b.amount);
      if (!amount || amount <= 0) return json({ error: 'المبلغ لازم يكون أكبر من صفر' }, 400);
      const entry = {
        id: crypto.randomUUID().slice(0, 8), clientId: targetId,
        date: b.date || new Date().toISOString().slice(0, 10),
        amount: round2(amount), note: String(b.note || '').trim(),
        createdAt: new Date().toISOString()
      };
      state.deposits.push(entry);
      await saveState(env, state);
      return json({ ok: true, entry });
    }
  }

  const depm = path.match(/^\/api\/deposits\/([^/]+)$/);
  if (depm && request.method === 'DELETE') {
    const state = await loadState(env);
    state.deposits = state.deposits || [];
    const entry = state.deposits.find(d => d.id === depm[1]);
    if (!entry) return json({ error: 'مش موجود' }, 404);
    const allowed = (user.role === 'client' && entry.clientId === me.clientId)
      || (isStaff(user) && can(user, 'clients'));
    if (!allowed) return json({ error: 'مش مسموح' }, 403);
    state.deposits = state.deposits.filter(d => d.id !== depm[1]);
    await saveState(env, state);
    return json({ ok: true });
  }

  /* ---------- محفظة الاشتراك — شحن رصيد + سجل الحركات ---------- */
  if (path === '/api/wallet/topup' && request.method === 'POST') {
    if (!(isStaff(user) && can(user, 'clients'))) return json({ error: 'مش مسموح' }, 403);
    const b = await request.json().catch(() => ({}));
    const amount = Number(b.amount);
    if (!amount || amount <= 0) return json({ error: 'المبلغ لازم يكون أكبر من صفر' }, 400);
    if (!b.clientId) return json({ error: 'محتاجين clientId' }, 400);
    const state = await loadState(env);
    const client = state.clients.find(c => c.id === b.clientId);
    if (!client) return json({ error: 'العميل مش موجود' }, 404);
    client.walletBalance = round2((Number(client.walletBalance) || 0) + amount);
    await saveState(env, state);
    await env.DB.prepare(
      'INSERT INTO wallet_log (id, client_id, type, amount, balance_after, note, created_at, created_by) VALUES (?,?,?,?,?,?,?,?)'
    ).bind('WLG-' + crypto.randomUUID().slice(0, 8).toUpperCase(), b.clientId, 'topup', amount,
      client.walletBalance, String(b.note || '').trim(), new Date().toISOString(), me.email || me.role).run();
    return json({ ok: true, walletBalance: client.walletBalance });
  }

  if (path === '/api/wallet/log' && request.method === 'GET') {
    const staffAccess = isStaff(user) && can(user, 'clients');
    const qcid = url.searchParams.get('clientId');
    if (user.role === 'client' && qcid && qcid !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    const targetId = user.role === 'client' ? me.clientId : qcid;
    if (user.role !== 'client' && !staffAccess) return json({ error: 'مش مسموح' }, 403);
    if (!targetId) return json({ error: 'محتاجين clientId' }, 400);
    const { results } = await env.DB.prepare(
      'SELECT id, type, amount, balance_after, note, created_at FROM wallet_log WHERE client_id = ? ORDER BY created_at DESC LIMIT 200'
    ).bind(targetId).all();
    return json(results || []);
  }

  /* نظرة عامة على رصيد كل العملاء مرة واحدة — لزرار المحفظة في القائمة العلوية */
  if (path === '/api/wallet/overview' && request.method === 'GET') {
    if (!(isStaff(user) && can(user, 'clients'))) return json({ error: 'مش مسموح' }, 403);
    const state = await loadState(env);
    const rows = state.clients.map(c => ({
      clientId: c.id, name: c.name,
      walletBalance: round2(Number(c.walletBalance) || 0),
      walletFeePerOrder: Number(c.walletFeePerOrder) || 0
    }));
    return json(rows);
  }

  /* ---------- الشات الداخلي للفريق + التاسكات — الإدارة والموظفين بس ---------- */
  if (path === '/api/chat/messages') {
    if (!isStaff(user)) return json({ error: 'مش مسموح' }, 403);
    const chanId = url.searchParams.get('clientId') || null;
    if (request.method === 'GET') {
      const after = url.searchParams.get('after');
      const chanCond = chanId ? 'client_id = ?' : 'client_id IS NULL';
      const q = after
        ? env.DB.prepare(`SELECT id, client_id, author_id, author_name, body, created_at FROM chat_messages WHERE ${chanCond} AND created_at > ? ORDER BY created_at ASC LIMIT 300`)
            .bind(...(chanId ? [chanId, after] : [after]))
        : env.DB.prepare(`SELECT id, client_id, author_id, author_name, body, created_at FROM chat_messages WHERE ${chanCond} ORDER BY created_at DESC LIMIT 100`)
            .bind(...(chanId ? [chanId] : []));
      const { results } = await q.all();
      return json(after ? (results || []) : (results || []).reverse());
    }
    if (request.method === 'POST') {
      const b = await request.json().catch(() => ({}));
      const body = String(b.text || '').trim();
      if (!body) return json({ error: 'اكتب رسالة' }, 400);
      const msg = {
        id: 'MSG-' + crypto.randomUUID().slice(0, 10).toUpperCase(), client_id: chanId,
        author_id: me.uid, author_name: me.name || me.email, body, created_at: new Date().toISOString()
      };
      await env.DB.prepare('INSERT INTO chat_messages (id, client_id, author_id, author_name, body, created_at) VALUES (?,?,?,?,?,?)')
        .bind(msg.id, msg.client_id, msg.author_id, msg.author_name, msg.body, msg.created_at).run();
      return json({ ok: true, message: msg });
    }
  }

  if (path === '/api/chat/seen' && request.method === 'POST') {
    if (!isStaff(user)) return json({ error: 'مش مسموح' }, 403);
    await env.DB.prepare('UPDATE users SET chat_last_seen = ? WHERE id = ?').bind(new Date().toISOString(), me.uid).run();
    return json({ ok: true });
  }

  if (path === '/api/chat/unread' && request.method === 'GET') {
    if (!isStaff(user)) return json({ error: 'مش مسموح' }, 403);
    const row = await env.DB.prepare('SELECT chat_last_seen FROM users WHERE id = ?').bind(me.uid).first();
    const since = (row && row.chat_last_seen) || '1970-01-01T00:00:00.000Z';
    const msgCount = await env.DB.prepare('SELECT COUNT(*) AS n FROM chat_messages WHERE created_at > ? AND author_id != ?')
      .bind(since, me.uid).first();
    const taskCount = await env.DB.prepare("SELECT COUNT(*) AS n FROM tasks WHERE assigned_to = ? AND status = 'open'")
      .bind(me.uid).first();
    return json({ unreadMessages: (msgCount && msgCount.n) || 0, openTasks: (taskCount && taskCount.n) || 0 });
  }

  if (path === '/api/tasks') {
    if (!isStaff(user)) return json({ error: 'مش مسموح' }, 403);
    if (request.method === 'GET') {
      const { results } = await env.DB.prepare(
        'SELECT id, title, description, assigned_to, assigned_by, status, created_at, updated_at FROM tasks ORDER BY (status = "done"), created_at DESC LIMIT 300'
      ).all();
      return json(results || []);
    }
    if (request.method === 'POST') {
      const b = await request.json().catch(() => ({}));
      const title = String(b.title || '').trim();
      if (!title) return json({ error: 'اكتب عنوان التاسك' }, 400);
      const task = {
        id: 'TSK-' + crypto.randomUUID().slice(0, 8).toUpperCase(),
        title, description: String(b.description || '').trim(),
        assigned_to: b.assignedTo || null, assigned_by: me.uid,
        status: 'open', created_at: new Date().toISOString(), updated_at: new Date().toISOString()
      };
      await env.DB.prepare(
        'INSERT INTO tasks (id, title, description, assigned_to, assigned_by, status, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?)'
      ).bind(task.id, task.title, task.description, task.assigned_to, task.assigned_by, task.status, task.created_at, task.updated_at).run();
      return json({ ok: true, task });
    }
  }

  const tskm = path.match(/^\/api\/tasks\/([^/]+)$/);
  if (tskm && isStaff(user)) {
    const id = decodeURIComponent(tskm[1]);
    if (request.method === 'PATCH') {
      const b = await request.json().catch(() => ({}));
      const sets = [], vals = [];
      if (b.status !== undefined) { sets.push('status = ?'); vals.push(b.status === 'done' ? 'done' : 'open'); }
      if (b.assignedTo !== undefined) { sets.push('assigned_to = ?'); vals.push(b.assignedTo || null); }
      if (b.title !== undefined) { sets.push('title = ?'); vals.push(String(b.title).trim()); }
      if (b.description !== undefined) { sets.push('description = ?'); vals.push(String(b.description).trim()); }
      if (!sets.length) return json({ error: 'مفيش حاجة تتحدث' }, 400);
      sets.push('updated_at = ?'); vals.push(new Date().toISOString());
      vals.push(id);
      await env.DB.prepare(`UPDATE tasks SET ${sets.join(', ')} WHERE id = ?`).bind(...vals).run();
      return json({ ok: true });
    }
    if (request.method === 'DELETE') {
      await env.DB.prepare('DELETE FROM tasks WHERE id = ?').bind(id).run();
      return json({ ok: true });
    }
  }

  /* ---------- استيراد شيتات إيزي أوردرز و J&T ---------- */
  if (path === '/api/orders/bulk' && request.method === 'POST') {
    if (!can(user, 'orders')) return json({ error: 'مش مسموح' }, 403);
    const b = await request.json().catch(() => ({}));
    const rows = Array.isArray(b.rows) ? b.rows.slice(0, 2000) : [];
    if (!rows.length) return json({ error: 'الملف فاضي' }, 400);

    /* شيت إيزي أوردرز: بينشئ أوردرات أو بيحدّثها */
    if (b.mode === 'orders') {
      if (!b.clientId) return json({ error: 'اختار المتجر' }, 400);
      let created = 0, updated = 0, costed = 0;
      const skipped = [];

      /* بنجيب كتالوج منتجات العميل مرة واحدة عشان نحسب تكلفة البضاعة —
         الشيت بيقول سعر البيع بس، والتكلفة عندنا في المنتجات */
      const catalog = await listProducts(env, b.clientId);
      const byKey = new Map();
      catalog.forEach(pr => {
        if (pr.sku)  byKey.set(String(pr.sku).trim().toLowerCase(), pr);
        if (pr.name) byKey.set(String(pr.name).trim().toLowerCase(), pr);
      });
      const findProduct = r => {
        const sku = String(r.sku || '').split(',')[0].trim().toLowerCase();
        if (sku && byKey.has(sku)) return byKey.get(sku);
        const nm = String(r.product || '').split(' — ')[0].split(' + ')[0].trim().toLowerCase();
        return nm ? byKey.get(nm) : null;
      };
      for (const r of rows) {
        if (!r.name && !r.phone && !r.id) { skipped.push('صف فاضي'); continue; }
        const id = String(r.id || '').trim() || 'IM-' + crypto.randomUUID().slice(0, 8).toUpperCase();
        const exists = await env.DB.prepare('SELECT id FROM orders WHERE id = ?').bind(id).first();
        const st = r.state && ORDER_STATES.includes(r.state) ? r.state : mapEasyOrdersStatus(r.status);
        const qty = Number(r.qty) || 1;
        const match = findProduct(r);
        let cost = Number(r.productCost) || 0;
        if (!cost && match) { cost = (Number(match.cost) || 0) * qty; if (cost) costed++; }
        await insertOrderAndCharge(env, {
          id, clientId: b.clientId, ref: r.ref ? String(r.ref).trim() : null,
          date: (r.date || new Date().toISOString()).slice(0, 10),
          name: r.name || '', phone: String(r.phone || ''), gov: r.gov || '', address: r.address || '',
          product: r.product || '', productId: match ? match.id : null, productNote: r.productNote || '', qty,
          unitPrice: Number(r.unitPrice) || 0, total: Number(r.total) || 0,
          productCost: cost,
          shippingCost: r.shippingCost === undefined ? null : Number(r.shippingCost),
          otherCost: r.otherCost === undefined ? null : Number(r.otherCost),
          source: r.source || 'شيت إيزي أوردرز', note: r.note || '',
          awb: r.awb || null, state: st, checkpoint: STATE_TEXT[st] || ''
        }, null, { skipWhatsApp: true });
        exists ? updated++ : created++;
      }
      return json({ ok: true, created, updated, costed, skipped: skipped.length,
        noCost: created + updated - costed });
    }

    /* شيت J&T: بيطابق برقم البوليصة أو Order NO. */
    if (b.mode === 'tracking') {
      const scopedClientId = me.clientId || b.clientId || url.searchParams.get('clientId') || null;
      const scopedStoreId = activeStoreId || b.storeId || null;
      const rows2 = rows.map(r => ({ ...r, clientId: scopedClientId || r.clientId }));
      const result = await runTrackingImport(env, rows2, { clientId: scopedClientId, storeId: scopedStoreId });
      return json({ ok: true, ...result });
    }

    return json({ error: 'نوع الاستيراد غير معروف' }, 400);
  }

  /* ---------- الحسابات: المصاريف والتحصيلات ---------- */
  const rowToTx = r => ({
    id:r.id, type:r.type, date:r.date, category:r.category, amount:r.amount,
    currency:r.currency, method:r.method, clientId:r.client_id, storeId:r.store_id||null, note:r.note,
    createdBy:r.created_by
  });

  if (path === '/api/transactions') {
    const staffAccess = can(user, 'finance');
    const from = url.searchParams.get('from') || '1900-01-01';
    const to   = url.searchParams.get('to')   || '2999-12-31';

    if (request.method === 'GET') {
      if (user.role !== 'client' && !staffAccess) return json({ error: 'مش مسموح' }, 403);
      const targetClientId = me.clientId || url.searchParams.get('clientId') || null;
      if (targetClientId) {
        const { results } = await env.DB.prepare(
          `SELECT ${TX_COLS} FROM transactions WHERE client_id = ? ${activeStoreId ? 'AND store_id = ?' : ''} AND date >= ? AND date <= ? ORDER BY date DESC LIMIT 2000`
        ).bind(...(activeStoreId ? [targetClientId, activeStoreId, from, to] : [targetClientId, from, to])).all();
        return json((results || []).map(rowToTx));
      }
      if (!staffAccess) return json({ error: 'مش مسموح' }, 403);
      const { results } = await env.DB.prepare(
        `SELECT ${TX_COLS} FROM transactions WHERE date >= ? AND date <= ? ORDER BY date DESC LIMIT 2000`
      ).bind(from, to).all();
      return json((results || []).map(rowToTx));
    }

    if (request.method === 'POST') {
      const b = await request.json().catch(() => ({}));
      const clientId = user.role === 'client' ? me.clientId : (b.clientId || null);
      if (user.role !== 'client' && !staffAccess) return json({ error: 'مش مسموح' }, 403);
      const amount = Number(b.amount) || 0;
      if (!['expense','income'].includes(b.type)) return json({ error: 'النوع لازم يكون مصروف أو إيراد' }, 400);
      if (amount <= 0) return json({ error: 'المبلغ لازم يكون أكبر من صفر' }, 400);
      if (!b.category) return json({ error: 'اختار البند' }, 400);
      const storeId = activeStoreId || b.storeId || (clientId ? await defaultStoreId(env, clientId) : null);
      const id = b.id || 'TX-' + crypto.randomUUID().slice(0, 8).toUpperCase();
      if (b.id) {
        const existingTx = await env.DB.prepare('SELECT client_id, store_id FROM transactions WHERE id = ?').bind(id).first();
        if (existingTx && String(existingTx.client_id || '') !== String(clientId || '')) return json({ error: 'مش مسموح' }, 403);
        if (existingTx && activeStoreId && existingTx.store_id && existingTx.store_id !== activeStoreId) return json({ error: 'الحركة غير موجودة في هذا الفرع' }, 404);
      }
      await env.DB.prepare(
        `INSERT INTO transactions (${TX_COLS}) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
         ON CONFLICT(id) DO UPDATE SET
           type=excluded.type, date=excluded.date, category=excluded.category,
           amount=excluded.amount, currency=excluded.currency, method=excluded.method,
           store_id=excluded.store_id, note=excluded.note
         WHERE COALESCE(transactions.client_id, '') = COALESCE(excluded.client_id, '')`
      ).bind(id, b.type, b.date || new Date().toISOString().slice(0,10), b.category, amount,
        b.currency || 'EGP', b.method || '', clientId, storeId, b.note || '',
        me.email, new Date().toISOString()).run();
      return json({ ok: true, id });
    }
  }

  const tm = path.match(/^\/api\/transactions\/([^/]+)$/);
  if (tm && request.method === 'DELETE') {
    const id = decodeURIComponent(tm[1]);
    const scopedTx = await env.DB.prepare('SELECT client_id,store_id FROM transactions WHERE id = ?').bind(id).first();
    if (!scopedTx) return json({ error: 'مش موجودة' }, 404);
    if (activeStoreId && scopedTx.store_id !== activeStoreId) return json({ error: 'الحركة غير موجودة في هذا الفرع' }, 404);
    if (user.role === 'client') {
      if (scopedTx.client_id !== me.clientId) return json({ error: 'مش مسموح' }, 403);
    } else if (!can(user, 'finance')) {
      return json({ error: 'مش مسموح' }, 403);
    }
    await env.DB.prepare('DELETE FROM transactions WHERE id = ?').bind(id).run();
    return json({ ok: true });
  }

  /* ---------- النسخ الاحتياطي ---------- */
  /** بيجمع كل الجداول في كائن واحد. كلمات المرور بتتشال — النسخة ما تنفعش
      تسترجع الحسابات، وده مقصود: ملف نسخة مسروق ما يديش حد دخول للنظام */
  async function buildBackup(env) {
    const all = async (sql) => ((await env.DB.prepare(sql).all()).results) || [];
    return {
      version: 2,
      takenAt: new Date().toISOString(),
      state: maskClientSecrets(await loadState(env)),
      orders: await all(`SELECT ${ORDER_COLS} FROM orders`),
      products: await all(`SELECT ${PRODUCT_COLS} FROM products`),
      variants: await all('SELECT id, product_id, client_id, store_id, name, sku, stock, price, active, created_at FROM product_variants'),
      suppliers: await all('SELECT id, client_id, store_id, name, phone, note, active, created_at FROM suppliers'),
      customers: await all('SELECT id, client_id, store_id, name, phone, gov, address, tags, note, created_at FROM customers'),
      coupons: await all('SELECT id, client_id, store_id, code, type, value, active, expires_at, note, created_at FROM coupons'),
      transactions: await all('SELECT * FROM transactions'),
      users: await all('SELECT id, email, name, role, client_id, status, created_at, last_login FROM users')
    };
  }

  if (path === '/api/backup' && request.method === 'GET') {
    if (!can(user, 'settings')) return json({ error: 'مش مسموح' }, 403);
    const data = await buildBackup(env);
    const name = `konline-backup-${new Date().toISOString().slice(0, 10)}.json`;
    return new Response(JSON.stringify(data, null, 2), {
      headers: {
        'Content-Type': 'application/json; charset=utf-8',
        'Content-Disposition': `attachment; filename="${name}"`
      }
    });
  }

  /* استرجاع نسخة — بيمسح الأوردرات والمنتجات والحركات ويحط اللي في الملف.
     الحسابات وكلمات المرور ما بتتلمسش نهائياً */
  if (path === '/api/restore' && request.method === 'POST') {
    if (!can(user, 'settings')) return json({ error: 'مش مسموح' }, 403);
    const b = await request.json().catch(() => null);
    if (!b || !b.state || !Array.isArray(b.orders)) {
      return json({ error: 'الملف مش نسخة صالحة' }, 400);
    }
    if (b.confirm !== 'RESTORE') {
      return json({ error: 'محتاجين تأكيد صريح قبل الاسترجاع' }, 400);
    }

    await saveState(env, b.state);
    await env.DB.prepare('DELETE FROM orders').run();
    await env.DB.prepare('DELETE FROM products').run();
    await env.DB.prepare('DELETE FROM product_variants').run();
    await env.DB.prepare('DELETE FROM suppliers').run();
    await env.DB.prepare('DELETE FROM customers').run();
    await env.DB.prepare('DELETE FROM coupons').run();
    await env.DB.prepare('DELETE FROM transactions').run();

    for (const c of (b.customers || [])) {
      await env.DB.prepare(
        'INSERT INTO customers (id, client_id, store_id, name, phone, gov, address, tags, note, created_at) VALUES (?,?,?,?,?,?,?,?,?,?)'
      ).bind(c.id, c.client_id || c.clientId, c.store_id || c.storeId || await defaultStoreId(env,c.client_id||c.clientId), c.name || '', c.phone, c.gov || '', c.address || '',
        c.tags || '[]', c.note || '', c.created_at || new Date().toISOString()).run();
    }
    for (const o of b.orders) await insertOrder(env, rowToOrder(o));
    for (const p of (b.products || [])) {
      await env.DB.prepare(
        `INSERT INTO products (${PRODUCT_COLS}) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)`
      ).bind(p.id, p.client_id || p.clientId, p.store_id || p.storeId || await defaultStoreId(env,p.client_id||p.clientId), p.name, p.sku || '', p.category || '', p.price || 0,
        p.cost || 0, p.active === false ? 0 : 1, Math.max(0, Number(p.stock) || 0),
        Math.max(0, Number(p.lowStockThreshold ?? p.low_stock_threshold) || 5),
        p.created_at || new Date().toISOString()).run();
    }
    for (const v of (b.variants || [])) {
      await env.DB.prepare(
        'INSERT INTO product_variants (id, product_id, client_id, store_id, name, sku, stock, price, active, created_at) VALUES (?,?,?,?,?,?,?,?,?,?)'
      ).bind(v.id, v.product_id || v.productId, v.client_id || v.clientId, v.store_id || v.storeId || await defaultStoreId(env,v.client_id||v.clientId), v.name, v.sku || '',
        Math.max(0, Number(v.stock) || 0), v.price != null ? Number(v.price) : null,
        v.active === false ? 0 : 1, v.created_at || new Date().toISOString()).run();
    }
    for (const s of (b.suppliers || [])) {
      await env.DB.prepare(
        'INSERT INTO suppliers (id, client_id, store_id, name, phone, note, active, created_at) VALUES (?,?,?,?,?,?,?,?)'
      ).bind(s.id, s.client_id || s.clientId, s.store_id || s.storeId || await defaultStoreId(env,s.client_id||s.clientId), s.name, s.phone || '', s.note || '',
        s.active === false ? 0 : 1, s.created_at || new Date().toISOString()).run();
    }
    for (const cp of (b.coupons || [])) {
      await env.DB.prepare(
        'INSERT INTO coupons (id, client_id, store_id, code, type, value, active, expires_at, note, created_at) VALUES (?,?,?,?,?,?,?,?,?,?)'
      ).bind(cp.id, cp.client_id || cp.clientId, cp.store_id || cp.storeId || await defaultStoreId(env,cp.client_id||cp.clientId), cp.code, cp.type || 'fixed', Number(cp.value) || 0,
        cp.active === false ? 0 : 1, cp.expires_at || null, cp.note || '', cp.created_at || new Date().toISOString()).run();
    }
    for (const t of (b.transactions || [])) {
      await env.DB.prepare(
        `INSERT INTO transactions (${TX_COLS}) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)`
      ).bind(t.id, t.type, t.date, t.category, t.amount, t.currency || 'EGP',
        t.method || '', t.client_id || null, t.store_id || t.storeId || (t.client_id?await defaultStoreId(env,t.client_id):null), t.note || '', t.created_by || '',
        t.created_at || new Date().toISOString()).run();
    }
    return json({ ok: true, orders: b.orders.length,
      products: (b.products || []).length, transactions: (b.transactions || []).length });
  }

  /* تشغيل التتبع يدوياً */
  if (path === '/api/track-now' && request.method === 'POST' && can(user, 'orders')) {
    return json({ ok: true, changed: await syncShipments(env) });
  }

  return json({ error: 'مسار غير معروف' }, 404);
}

async function handleWebhook(request, env, path) {
  /* إيزي أوردرز */
  if (path === '/webhooks/easyorders') {
    if (env.EASYORDERS_WEBHOOK_SECRET) {
      const sent = request.headers.get('secret') || '';
      if (!safeEqual(sent, env.EASYORDERS_WEBHOOK_SECRET)) return json({ error: 'secret غير صحيح' }, 401);
    }
    const p = await request.json().catch(() => ({}));

    if (p.event_type === 'order-status-update') {
      const paymentEvent = createProviderPaymentEvent(p.new_status,{
        reference:p.payment_ref_id,at:p.updated_at
      });
      if (paymentEvent) {
        // Legacy unscoped hook can only assert payment with a configured,
        // verified webhook secret. Never infer payment from COD collection.
        if (!env.EASYORDERS_WEBHOOK_SECRET) return json({ error:'التحقق من مصدر الدفع غير متاح' },401);
        const matching = await env.DB.prepare('SELECT id,client_id FROM orders WHERE id=?').bind(p.order_id).first();
        if (!matching) return json({ok:true,event:'payment-update',ignored:true});
        const recorded=await appendProviderPaymentEvent(env.DB,{
          orderId:matching.id,clientId:matching.client_id,event:paymentEvent
        });
        const persisted=recorded ? paymentEvent.paymentStatus : paymentFromHistory(
          (await env.DB.prepare('SELECT history FROM orders WHERE id=? AND client_id=?')
            .bind(matching.id,matching.client_id).first())?.history
        ).status;
        return json({ok:true,event:'payment-update',paymentStatus:persisted,ignored:!recorded});
      }
      const st = mapEasyOrdersStatus(p.new_status);
      await env.DB.prepare('UPDATE orders SET state = ?, checkpoint = ? WHERE id = ?')
        .bind(st, STATE_TEXT[st] || '', p.order_id).run();
      return json({ ok: true, event: 'status-update' });
    }

    if (!p.id) return json({ error: 'بايلود ناقص' }, 400);
    const state = await loadState(env);
    const client = state.clients.find(c => c.storeId === p.store_id);
    if (!client) return json({ ok: true, note: 'store_id مش مربوط بعميل — اربطه من تبويب العملاء' });

    await ensureProductsFromCart(env, client.id, p.cart_items);

    await insertOrderAndCharge(env, {
      id: p.id, clientId: client.id,
      date: String(p.created_at || new Date().toISOString()).slice(0, 10),
      name: p.full_name || '', phone: p.phone || '', gov: p.government || '', address: p.address || '',
      product: (p.cart_items || []).map(c => c.product && c.product.name).filter(Boolean).join(' + '),
      productNote: productNoteFromCart(p.cart_items),
      qty: (p.cart_items || []).reduce((s, c) => s + (Number(c.quantity) || 1), 0) || 1,
      total: Number(p.total_cost) || 0, source: 'المتجر (إيزي أوردرز)', note: '',
      awb: null, state: mapEasyOrdersStatus(p.status), checkpoint: STATE_TEXT[mapEasyOrdersStatus(p.status)]
    }, client.name);
    const verifiedInitialPayment=env.EASYORDERS_WEBHOOK_SECRET
      ? createProviderPaymentEvent(p.status,{reference:p.payment_ref_id,at:p.created_at})
      : null;
    if (verifiedInitialPayment) {
      await appendProviderPaymentEvent(env.DB,{
        orderId:p.id,clientId:client.id,event:verifiedInitialPayment
      });
    }
    return json({ ok: true, event: 'order-created', id: p.id });
  }

  /* دفعات التتبع */
  if (path === '/webhooks/tracking') {
    const expectedSecret = String(env.TRACKING_WEBHOOK_SECRET || '').trim();
    const sentSecret = String(request.headers.get('x-tracking-secret') || request.headers.get('secret') || '').trim();
    if (!expectedSecret || !safeEqual(sentSecret, expectedSecret)) {
      return json({ error: 'توقيع webhook التتبع غير صالح أو غير مهيأ', code: 'TRACKING_WEBHOOK_UNAUTHORIZED' }, 401);
    }
    const b = await request.json().catch(() => ({}));
    const awb = b.trackNo || b.tracking_number || (b.data && b.data.trackNo);
    const raw = b.latestEvent || b.status || (b.data && b.data.latestEvent) || '';
    if (!awb) return json({ error: 'رقم بوليصة ناقص' }, 400);
    const st = mapJTStatus(raw);
    await env.DB.prepare("UPDATE orders SET state = ?, checkpoint = ? WHERE awb = ? AND state NOT IN ('collected','returned','cancelled')")
      .bind(st, raw || STATE_TEXT[st], awb).run();
    return json({ ok: true, state: st });
  }

  return json({ error: 'مسار غير معروف' }, 404);
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname;
    try {
      if (path.startsWith('/api/')) return await handleApi(request, env, url, path);
      if (path.startsWith('/webhooks/')) {
        if (request.method !== 'POST') return json({ error: 'POST بس' }, 405);
        return await handleWebhook(request, env, path);
      }
      if (path === '/health') return json({ ok: true });
      /* أي حاجة تانية: الداشبورد نفسه */
      return env.ASSETS.fetch(request);
    } catch (err) {
      console.error(err);
      return json({ error: 'حصل خطأ في السيرفر' }, 500);
    }
  },

  async scheduled(event, env, ctx) {
    ctx.waitUntil(syncShipments(env).then(n => console.log('حدّثنا ' + n + ' شحنة')));

    /* نسخة احتياطية يومية في R2 — بتشتغل لو الـ bucket مربوط بس.
       بنحتفظ بيوم واحد لكل تاريخ، فالتخزين ما بيكبرش */
    if (env.BACKUPS) {
      ctx.waitUntil((async () => {
        try {
          const all = async (sql) => ((await env.DB.prepare(sql).all()).results) || [];
          const data = {
            version: 2, takenAt: new Date().toISOString(),
            state: await loadState(env),
            orders: await all(`SELECT ${ORDER_COLS} FROM orders`),
            products: await all(`SELECT ${PRODUCT_COLS} FROM products`),
            variants: await all('SELECT id, product_id, client_id, name, sku, stock, price, active, created_at FROM product_variants'),
            suppliers: await all('SELECT id, client_id, name, phone, note, active, created_at FROM suppliers'),
            customers: await all('SELECT id, client_id, name, phone, gov, address, tags, note, created_at FROM customers'),
            coupons: await all('SELECT id, client_id, code, type, value, active, expires_at, note, created_at FROM coupons'),
            transactions: await all('SELECT * FROM transactions'),
            users: await all('SELECT id, email, name, role, client_id, status FROM users')
          };
          const key = `backup-${new Date().toISOString().slice(0, 10)}.json`;
          await env.BACKUPS.put(key, JSON.stringify(data));
          console.log('اتحفظت نسخة: ' + key);
        } catch (e) { console.error('فشل النسخ الاحتياطي:', e.message); }
      })());
    }
  }
};
