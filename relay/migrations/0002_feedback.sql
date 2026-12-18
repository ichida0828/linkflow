-- ユーザーからのご意見の表（docs/protocol.md 14 節）
-- IP アドレスや端末 ID は保存しない。連絡先は本人が書いたときだけ入る
CREATE TABLE IF NOT EXISTS feedback (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  created_at INTEGER NOT NULL,
  platform TEXT NOT NULL,
  message TEXT NOT NULL,
  contact TEXT,
  app_version TEXT,
  edition TEXT,
  device TEXT,
  os TEXT,
  transport TEXT
);
CREATE INDEX IF NOT EXISTS feedback_created_at ON feedback (created_at);
