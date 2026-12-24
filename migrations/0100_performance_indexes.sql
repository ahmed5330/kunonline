-- 0100_performance_indexes.sql
-- Non-destructive composite indexes for hot Commerce OS queries:
-- Dashboard, Orders Page, Customer Service, Accounting, COD, Wallet, Marketing, EasyOrders & J&T sync.
-- Every statement uses IF NOT EXISTS so re-application is safely idempotent.

CREATE INDEX IF NOT EXISTS idx_orders_client_store_state_date
  ON orders (client_id, store_id, state, date);

CREATE INDEX IF NOT EXISTS idx_orders_client_store_collected_at
  ON orders (client_id, store_id, collected_at)
  WHERE state = 'collected';

CREATE INDEX IF NOT EXISTS idx_orders_client_store_ref
  ON orders (client_id, store_id, ref)
  WHERE ref IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_orders_client_phone
  ON orders (client_id, phone);

CREATE INDEX IF NOT EXISTS idx_order_billing_client_status
  ON order_billing (client_id, status);

CREATE INDEX IF NOT EXISTS idx_order_mgmt_fees_client_store_status
  ON order_management_fees (client_id, store_id, status);

CREATE INDEX IF NOT EXISTS idx_tx_client_store_type_date
  ON transactions (client_id, store_id, type, date);

CREATE INDEX IF NOT EXISTS idx_cdm_client_store_date
  ON campaign_daily_metrics (client_id, store_id, metric_date);

CREATE INDEX IF NOT EXISTS idx_order_attr_client_campaign
  ON order_attribution (client_id, campaign_id, order_id);

CREATE INDEX IF NOT EXISTS idx_dup_links_canonical
  ON order_duplicate_links (canonical_order_id);

CREATE INDEX IF NOT EXISTS idx_wallet_log_client_ref
  ON wallet_log (client_id, reference_type, reference_id);

CREATE INDEX IF NOT EXISTS idx_store_conn_provider_status
  ON store_connections (provider, status, client_id);
