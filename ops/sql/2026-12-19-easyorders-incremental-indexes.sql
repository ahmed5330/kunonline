-- Kun Online — additive D1 indexes for the Easy Orders ingest path.
-- APPROVAL ONLY: do not run from CI and do not apply to Production or Preview
-- without explicit approval. Additive only: no deletes, backfills or resets.
-- Apply one statement at a time and watch D1 rows-read / write usage.

-- The ingest looks an order up by (client_id, store_id, ref). Production has no
-- index for it (Preview has idx_orders_scope_ref), so SQLite falls back to
-- idx_orders_store and scans every order of the store on each ingest.
CREATE INDEX IF NOT EXISTS idx_orders_scope_ref
  ON orders(client_id, store_id, ref);

-- The ingest looks a customer up by (client_id, store_id, phone). No index
-- covers phone anywhere, so each new order scans the customers table.
CREATE INDEX IF NOT EXISTS idx_customers_scope_phone
  ON customers(client_id, store_id, phone);
