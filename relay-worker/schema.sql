CREATE TABLE IF NOT EXISTS pairings (
  nonce_hash TEXT PRIMARY KEY,          -- hex SHA-256 of raw nonce
  poll_secret_hash TEXT NOT NULL,       -- hex SHA-256 of poll_secret
  chat_id INTEGER,                      -- populated by /tg-webhook
  device_token_plain_ephemeral TEXT,    -- short-lived 60s pickup payload, cleared on poll
  expires_at INTEGER NOT NULL,          -- unix epoch seconds
  consumed INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_pairings_expires ON pairings(expires_at);

CREATE TABLE IF NOT EXISTS devices (
  token_hash TEXT PRIMARY KEY,          -- hex SHA-256(device_token)
  chat_id INTEGER NOT NULL,
  is_blocked INTEGER NOT NULL DEFAULT 0,
  created_at INTEGER NOT NULL,
  last_seen_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_devices_chat_id ON devices(chat_id);

CREATE TABLE IF NOT EXISTS track_cache (
  track_key TEXT PRIMARY KEY,           -- sha256(norm_artist + "|" + norm_title + "|" + variant_sig)
  file_id TEXT NOT NULL,
  title TEXT NOT NULL,
  performer TEXT NOT NULL,
  duration_sec INTEGER,
  file_size_bytes INTEGER,
  created_at INTEGER NOT NULL,
  hit_count INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS delivery_idempotency (
  idempotency_key TEXT PRIMARY KEY,     -- "<token_hash_prefix>:<song_id>:<attempt_window>"
  status TEXT NOT NULL,                 -- IN_FLIGHT | DELIVERED
  message_id INTEGER,
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_idem_created ON delivery_idempotency(created_at);
