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

1. **A bounded lookahead instead of a 30-id walk.** Each tick probes `highest+1`. When that is empty, the widening sweep probes `+2, +4, +8, +16, +30`, so an order hidden behind a hole is still seen in the same run instead of never. A hit opens the contiguous burst walk, which stops after `BURST_MISS_LIMIT` (2) gaps.
2. **The cursor never steps over an id it did not read.** A hit at `highest+1` advances the cursor; a hit further out leaves the cursor at the first unread id and the contiguous scan reads the range on the following runs, then closes it.
3. **The cheap probe runs every tick; only the widening sweep backs off.** Backoff ladder 5, 5, 15, 15, 30 minutes (`easyOrdersRecoveryIdleStreak`, `easyOrdersRecoveryNextProbeAt`). A normal new order is therefore still seen within five minutes, always.
4. **Backoff is only allowed when webhooks are proven.** A store that delivered a webhook in the last 24 hours backs off to 30 minutes at most. A store that never delivered one has no proven path but the scan, so it sweeps every tick and never backs off.
5. **A webhook clears the backoff** (`rememberEasyOrdersShortId` writes `easyOrdersRecoveryIdleStreak:0`, `easyOrdersRecoveryNextProbeAt:null`).
6. **Unchanged orders are not re-ingested.** Before calling the canonical ingest the scan reads the stored row and compares every column the ingest would write (state, total, qty, phone, name, gov, address, product, product note). Identical means the cursor advances and nothing is written.
7. **A gap always wins.** `cursor <= highest` bypasses the backoff.

`src/index-commerce-v34.js` — the webhook checkpoint resets the idle backoff (point 5).

`src/commerce-order-sync.js` — `normalizePhone` is exported so the comparison uses the exact same normalisation the ingest does (no behaviour change).

`ops/sql/2026-12-19-easyorders-incremental-indexes.sql` — additive indexes for the two lookups the ingest runs per order. **Not applied, approval only.**

## The N+1 hole case

Short IDs are not guaranteed contiguous: an order can be deleted in Easy Orders, assigned a number and never committed, or its status callback can be lost. Nothing in the provider's documentation promises a dense sequence, and this codebase already carries `easyOrdersRecoveryPendingShortIds`, `waiting_for_provider_order` and a 30-id ahead window because of exactly that (see `docs/2026-10-24-easyorders-sync-incident.md`, "delayed provider Short IDs"). So the hole case cannot be dismissed and is handled:

| Situation | When the order behind the hole is seen |
| --- | --- |
| Webhooks proven (one in the last 24h), no gap open | next widening sweep: at most 30 minutes (ladder 5/5/15/15/30) |
| No webhook ever delivered, or a gap already open | every tick sweeps: at most 5 minutes |
| Any webhook arrives | backoff cleared, sweep on the next tick |
| Order at `highest+1` (no hole) | every tick, at most 5 minutes, always |

Once the order is seen, the cursor closes the range behind it: one extra run per 29 unread ids.

Tested: `scripts/easyorders-incremental-sync-test.mjs` scenario 8 runs exactly this — 501 missing, 502 present, its webhook never arrives — and asserts 502 is found and ingested in the same run, that the cursor is not moved over the hole, that the connection reports `catching_up`, and that the following run re-reads 502 without writing it and closes the gap at 503.

## Cost after the change

Simulated with a frozen clock over 288 five-minute ticks (one store, one day, no orders arriving), running the real module against a stubbed D1:

| | before | after, webhooks proven | after, no webhook ever |
| --- | --- | --- | --- |
| EasyOrders requests / day | 8,640 | **558** (−93.5%) | **1,728** (−80%) |
| D1 statements / day (idle) | 1,152 | **1,152** (unchanged) | **1,152** (unchanged) |

**The two numbers are separate and must not be added up.** The idle ticks still write a heartbeat (`easyOrdersRecoveryLastRunAt`) plus three reads (connections, secrets, config), so D1 cost per idle tick is unchanged at 4 statements. What the change removes on the idle path is provider requests only.

The D1 saving is on the order path, measured the same way (one run, one order, same stub):

| One run | before | after |
| --- | --- | --- |
| Order already stored at `highest+1` | 30 requests, 13 statements (9 reads, 2 inserts, 2 updates) | 3 requests, 5 statements (4 reads, 0 inserts, 1 update) |
| Brand-new order at `highest+1` | 30 requests, 14 statements | 3 requests, 14 statements (unchanged — new data must be written) |

So per order that the webhook already delivered and the scan re-reads, D1 goes from 9 reads + 2 writes to 1 read + 0 writes. At 50 such orders a day that is 650 → 250 statements. The indexes in `ops/sql/` cut the rows read inside those statements further, and they are the only part of this that needs D1 approval.

## What this does not fix

- **Deletes.** Easy Orders sends no delete event and the API has no "deleted since". A cancelled order arrives as a status change; an order deleted in Easy Orders stays in Kun Online.
- **Status changes between webhooks.** A missed status webhook is only recovered when the Short-ID scan reaches that order again, which it does not once the cursor has passed it. Closing that gap needs the Admin API list (unavailable until 2027) or a periodic re-read of the newest N orders — a deliberate trade, not an oversight.
- **D1 rows read on the ingest itself.** The order snapshot filters on `(id=? OR ref=?)`. Production has no index on `ref` (Preview has `idx_orders_scope_ref`), and `customers` has no index on `phone` anywhere, so each lookup can scan the store's orders and the whole customers table. The SQL file in `ops/sql/` fixes both; it needs approval before it is applied.

## Verification

- `node scripts/easyorders-incremental-sync-test.mjs` — 9 scenarios: bounded lookahead on an idle tick, sweep deferred inside the backoff, sweep every tick when no webhook has ever arrived, the N+1 hole reaching N+2 in the same run, unchanged order skipped with zero writes, new order ingested, provider failure leaves the cursor untouched, first-run seed and its 80-Short-ID window, webhook backoff reset wired in v34.
- Existing suites still pass: `scripts/order-sync-test.mjs`, `scripts/easyorders-health-freshness-test.mjs`, `scripts/easyorders-sync-concurrency-sqlite-test.mjs`, `scripts/easyorders-provider-waiting-reader-test.mjs`, `scripts/order-workflow-store-visibility-regression-test.mjs`, `scripts/payment-status-evidence-test.mjs`.

Not verified: the deployed Production build, live D1 read/write counters and the live request count against Easy Orders. The numbers above come from running this module against a stubbed D1 with a frozen clock, not from Cloudflare analytics.

## Delivery

Branch pushed: `perf/easyorders-incremental-sync-20261219` at `9f84af59` plus the follow-up commits for the lookahead. No merge, no deploy, no D1 change.
