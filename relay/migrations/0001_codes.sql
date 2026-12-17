-- 無料コードの表（コードそのものは保存せず SHA-256 だけを置く）
CREATE TABLE IF NOT EXISTS codes (
  code_hash TEXT PRIMARY KEY,
  device_id TEXT,
  expires_at INTEGER,
  revoked INTEGER NOT NULL DEFAULT 0,
  created_at INTEGER NOT NULL,
  note TEXT
);
