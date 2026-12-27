-- Index the tenant-scoped mobile notification cursor by its actual timestamp column.
-- Reversible, no data or financial-ledger mutation; applied to production-backed Preview only after review.
CREATE INDEX IF NOT EXISTS idx_orders_client_store_created_id
  ON orders (client_id, store_id, created_at, id);
