# Kun Online — Zero-Data-Loss Production / Preview Separation Runbook

> **Status:** Preparation & Execution Guide (NO automatic execution from CI).
> **Why:** Currently `kunonline` (Production Worker) forwards `/api/*` via Service Binding to `kunonline-preview` (Preview Worker & `kunonline-preview` D1) because live customer orders, wallets, and encrypted J&T/EasyOrders credentials reside in `kunonline-preview` D1. Any future Preview schema/code test shares the live customer database until cutover is completed.

---

## Pre-Cutover Rules
1. **Never** run `wrangler d1` mutations on live D1 from GitHub Actions without manual approval and a verified private backup in Cloudflare R2.
2. **Never** upload D1 `.sql` dumps to public GitHub Artifacts (`d1-ops.yml` is now hardened against this).
3. **Never** change `INTEGRATION_ENCRYPTION_KEY` or `TOKEN_ENC_KEY` in-place without re-encrypting `integration_secrets` and `state.json` first (doing so immediately breaks J&T & EasyOrders decryption!).
4. Keep `kun-online.com` DNS registrar renewal verified before switching custom domains.

---

## Step-by-Step Cutover Plan (Zero Data Loss, Reversible)

### Phase A — Snapshot & Create Isolated Staging D1
1. Enable a short maintenance banner (5–10 minutes off-peak, e.g., 04:00 Cairo time) to freeze order/wallet writes.
2. Export the canonical live D1 (`kunonline-preview`) to a **private** Cloudflare R2 bucket (`D1_BACKUP_R2_BUCKET`):
   - Verify non-empty export & SHA-256 checksum.
3. Create a brand-new D1 database `kunonline-staging` (fresh UUID) for Preview/QA testing:
   - Apply all migrations `0000`..`0100` to `kunonline-staging`.
   - Seed ONLY synthetic test tenants/orders — **zero real customer PII, zero real J&T/EasyOrders/Meta credentials**.
   - Configure a distinct `INTEGRATION_ENCRYPTION_KEY` and `SESSION_SECRET` on the Staging/Preview Worker.

### Phase B — Promote Live Canonical D1 Ownership to Production
1. Bind the canonical live D1 directly to the Production Worker (`kunonline`) as `DB` (while preserving the existing `INTEGRATION_ENCRYPTION_KEY` & `TOKEN_ENC_KEY` so every J&T and EasyOrders secret decrypts seamlessly with zero re-entry!).
2. Apply `migrations/0100_performance_indexes.sql` (non-destructive `CREATE INDEX IF NOT EXISTS`).
3. Update `wrangler.production.toml` entrypoint to serve the unified canonical runtime directly (removing the `/api/*` Service Binding hop to `kunonline-preview`).
4. Point `wrangler.preview.toml` exclusively to `kunonline-staging` D1 with its own separate secrets.
5. Update `scripts/verify-preview-config.mjs` and `scripts/verify-production-config.mjs` in the same PR so CI permanently enforces hard isolation (Production Worker ↔ Production D1; Preview Worker ↔ Staging D1).

### Phase C — Verification & Rollback
1. Run read-only smoke checks against Production:
   - `GET /api/me`, `GET /api/dashboard`, `GET /api/orders/page`, `GET /api/accounting/monthly`, `GET /health/easyorders-sync`.
   - Verify J&T & EasyOrders connections report healthy/configured without decryption errors.
   - Verify Preview/Staging cannot read or mutate any Production tenant/order/wallet.
2. **Instant Rollback (< 60s):** If any check fails, run `wrangler rollback` on `kunonline` to restore the previous Worker version immediately — no D1 rows were dropped or altered.
