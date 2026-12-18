# Easy Orders sync — updates only, not a full re-read

**Branch:** `perf/easyorders-incremental-sync-20261219` · **Base:** `main` @ `f7bb2f1` · **No merge, no deploy, no migration.**

## What the sync does today

Easy Orders' public API (the `Api-Key` / `external-apps` endpoints) has **no list endpoint**: an order can only be read one at a time, by order id or by Short ID, or received by webhook. The 2026 Admin API (`/api/partners-apps/v1/orders`) does have a cursor list with `created_since`, but its own docs say the developer platform runs on staging until the end of January 2027, so it is not available to this integration yet. Anything called "incremental" here therefore has to be built on the two primitives that exist: the webhook, and a Short-ID cursor.

Three paths run in Production:

| Path | Trigger | What it does |
| --- | --- | --- |
| Webhook | Easy Orders POSTs an order or a status change | Canonical ingest (`handleEasyOrdersWebhook`) |
| Scheduled recovery (`reconcileEasyOrdersOrders`) | `*/5 * * * *` cron, budget 30 requests | Seeds from the last webhook Short ID, walks the cursor, probes ahead |
| Legacy parity fallback (`index-production-sync.js`) | same 5-minute tick when the canonical path reports `waiting_for_short_id` or `error` | Re-walks the last 80 Short IDs through the webhook path |

Per 5-minute tick, per connected store, the recovery path costs:

- **30 upstream requests.** With `MAX_AHEAD_MISSES=30` and a 30-request budget, an idle store spends the whole budget probing `highest+1 … highest+30`, every one of them a guaranteed 404. That is **8,640 requests per store per day** to discover that nothing happened.
- **1 config write** (the recovery checkpoint), plus 1 connection read, 1 secrets read and 1 `stores` read.
- **A full re-ingest for every order the webhook already delivered.** The webhook raises `easyOrdersRecoveryHighestShortId` but not the cursor, so the next tick walks that gap and calls the canonical ingest again for orders that are already stored. Each of those costs about 5 D1 reads (secrets, store, order snapshot, id collision, customer) and 2 writes (order upsert, `last_sync_at`), even when not one field changed.

## What this branch changes

`src/easyorders-order-reconciliation.js`

1. **One probe instead of thirty.** The ahead scan probes `highest+1`. A miss ends the run at once. Only a hit opens the burst walk, which stops after `BURST_MISS_LIMIT` (2) consecutive misses and never exceeds the existing `MAX_AHEAD_MISSES` cap.
2. **Idle backoff.** A miss stores `easyOrdersRecoveryIdleStreak` and `easyOrdersRecoveryNextProbeAt`. The next runs inside that window cost **no provider request at all** (one heartbeat write keeps `/health/easyorders-sync` fresh, which is what the 20-minute freshness check reads). The ladder is 5, 5, 15, 15, 30, 30, then 60 minutes.
3. **A webhook clears the backoff.** `rememberEasyOrdersShortId` now also writes `easyOrdersRecoveryIdleStreak:0` and `easyOrdersRecoveryNextProbeAt:null`, so a live store is checked on the next tick and a quiet store stops being polled.
4. **Unchanged orders are not re-ingested.** Before calling the canonical ingest, the scan reads the stored row and compares every column the ingest would write (state, total, qty, phone, name, gov, address, product, product note). Identical means the cursor advances and nothing is written.
5. **A gap always wins.** `cursor <= highest` bypasses the backoff, so an order that the webhook never delivered is still fetched on the next tick.

`src/index-commerce-v34.js` — the webhook checkpoint resets the idle backoff (point 3).

`src/commerce-order-sync.js` — `normalizePhone` is exported so the comparison uses the exact same normalisation the ingest does (no behaviour change).

`ops/sql/2026-12-19-easyorders-incremental-indexes.sql` — additive indexes for the two lookups the ingest runs per order. **Not applied, approval only.**

## Cost after the change

Per idle store, per day: **≈28 upstream requests instead of 8,640** (99.7%). Per order that the webhook already delivered: **1 D1 read instead of ~5 reads and 2 writes.**

A day with no orders at all: 2 probes at 5 minutes, 2 at 15, 2 at 30, then one an hour — about 28 requests.

A day with traffic: each webhook resets the streak, so the tick after it spends 1 probe, and if that probe finds the delivered order it spends 2 more to close the burst. Requests now scale with order volume rather than with the number of ticks.

## What this does not fix

- **Deletes.** Easy Orders sends no delete event and the API has no "deleted since". A cancelled order arrives as a status change; an order deleted in Easy Orders stays in Kun Online.
- **Status changes between webhooks.** A missed status webhook is only recovered when the Short-ID scan reaches that order again, which it does not once the cursor has passed it. Closing that gap needs the Admin API list (unavailable until 2027) or a periodic re-read of the newest N orders — a deliberate trade, not an oversight.
- **D1 rows read on the ingest itself.** The order snapshot filters on `(id=? OR ref=?)`. Production has no index on `ref` (Preview has `idx_orders_scope_ref`), and `customers` has no index on `phone` anywhere, so each lookup can scan the store's orders and the whole customers table. The SQL file in `ops/sql/` fixes both; it needs approval before it is applied.

## Verification

- `node scripts/easyorders-incremental-sync-test.mjs` — 7 scenarios: one-probe idle run, backoff honoured, unchanged order skipped with zero writes, new order ingested, provider failure leaves the cursor untouched, first-run seed and its 80-Short-ID window.
- Existing suites still pass: `scripts/order-sync-test.mjs`, `scripts/easyorders-health-freshness-test.mjs`, `scripts/easyorders-sync-concurrency-sqlite-test.mjs`, `scripts/easyorders-provider-waiting-reader-test.mjs`, `scripts/order-workflow-store-visibility-regression-test.mjs`, `scripts/payment-status-evidence-test.mjs`.

Not verified: the deployed Production build, live D1 read/write counters and the live request count against Easy Orders. The numbers above are computed from the code paths, not read from Cloudflare analytics.
