/* بناء استعلام صفحة أوردرات واحدة: الفلترة والفرز والعدّ على السيرفر.
   دالة نقية (بتاخد بارامترات وترجّع SQL + binds) عشان تتغطى باختبار على SQLite. */

export const ORDERS_PAGE_TAB_STATES = {
  needs_action: ['pending', 'no_answer'],
  pending: ['pending'],
  no_answer: ['no_answer'],
  confirmed: ['confirmed'],
  preparing: ['preparing'],
  shipped: ['shipped'],
  delivered: ['signed', 'collected'],
  deferred: ['deferred'],
  returned: ['returned'],
  cancelled: ['cancelled']
};

const WORKFLOW_CASE = "CASE state WHEN 'pending' THEN 0 WHEN 'no_answer' THEN 1 WHEN 'confirmed' THEN 2 WHEN 'preparing' THEN 3 WHEN 'shipped' THEN 4 WHEN 'signed' THEN 5 WHEN 'collected' THEN 6 WHEN 'deferred' THEN 7 WHEN 'returned' THEN 8 WHEN 'cancelled' THEN 9 ELSE 99 END";

const clampInt = (value, min, max, fallback) => {
  const n = Number(value);
  if (!Number.isFinite(n)) return fallback;
  return Math.min(max, Math.max(min, Math.trunc(n)));
};

/**
 * @returns {{limit:number,offset:number,tab:string,sort:string,dir:string,
 *            pageSql:string,pageBinds:any[],countsSql:string,countsBinds:any[],totalSql:string,totalBinds:any[]}}
 */
export function buildOrdersPageQuery({ clientId = null, storeId = null, limit, offset, tab, q, source, from, to, sort, dir } = {}) {
  const size = clampInt(limit, 5, 200, 50);
  const skip = clampInt(offset, 0, 1e9, 0);
  const tabKey = String(tab || 'needs_action').trim();
  const sortKey = ['age', 'total', 'state'].includes(String(sort || '').trim()) ? String(sort).trim() : 'age';
  const sortDir = String(dir || 'asc').toLowerCase() === 'desc' ? 'DESC' : 'ASC';

  const baseWhere = [];
  const baseBinds = [];
  if (clientId) { baseWhere.push('client_id = ?'); baseBinds.push(clientId); }
  if (storeId) { baseWhere.push('store_id = ?'); baseBinds.push(storeId); }
  if (source) { baseWhere.push("COALESCE(source,'') = ?"); baseBinds.push(source); }
  const term = String(q || '').trim();
  if (term) {
    const like = `%${term}%`;
    baseWhere.push('(id LIKE ? OR ref LIKE ? OR name LIKE ? OR phone LIKE ? OR awb LIKE ? OR product LIKE ?)');
    baseBinds.push(like, like, like, like, like, like);
  }
  if (from) { baseWhere.push("date(COALESCE(NULLIF(TRIM(date),''),created_at)) >= date(?)"); baseBinds.push(from); }
  if (to) { baseWhere.push("date(COALESCE(NULLIF(TRIM(date),''),created_at)) <= date(?)"); baseBinds.push(to); }

  const states = ORDERS_PAGE_TAB_STATES[tabKey];
  const pageWhere = states ? [...baseWhere, `state IN (${states.map(() => '?').join(',')})`] : [...baseWhere];
  const pageBinds = states ? [...baseBinds, ...states] : [...baseBinds];
  const whereSql = clause => (clause.length ? `WHERE ${clause.join(' AND ')}` : '');
  const orderSql = sortKey === 'total'
    ? `total ${sortDir}, COALESCE(date, created_at) DESC`
    : sortKey === 'state'
      ? `${WORKFLOW_CASE} ${sortDir}, COALESCE(date, created_at) DESC`
      : `COALESCE(date, created_at) ${sortDir}, created_at DESC`;

  return {
    limit: size,
    offset: skip,
    tab: tabKey,
    sort: sortKey,
    dir: sortDir.toLowerCase(),
    totalSql: `SELECT COUNT(*) AS total FROM orders ${whereSql(pageWhere)}`,
    totalBinds: [...pageBinds],
    pageSql: `SELECT * FROM orders ${whereSql(pageWhere)} ORDER BY ${orderSql} LIMIT ? OFFSET ?`,
    pageBinds: [...pageBinds, size, skip],
    countsSql: `SELECT state, COUNT(*) AS c FROM orders ${whereSql(baseWhere)} GROUP BY state`,
    countsBinds: [...baseBinds]
  };
}
