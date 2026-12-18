-- D1 read reduction: the wallet safety-net query probes wallet_log for every
-- candidate order (topup lookup per client). The existing idx_wallet_client is
-- (client_id, created_at); the type filter is not part of it, so add the composite
-- the query actually filters on.
CREATE INDEX IF NOT EXISTS idx_wallet_client_type_created
  ON wallet_log(client_id, type, created_at);
