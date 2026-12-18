-- 003: remote sessions (connection history), file transfers, audit log
CREATE TABLE connection_sessions (
  id               TEXT PRIMARY KEY,
  user_id          TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  host_device_id   TEXT REFERENCES devices(id) ON DELETE SET NULL,
  viewer_device_id TEXT REFERENCES devices(id) ON DELETE SET NULL,
  host_name        TEXT NOT NULL,          -- snapshots, so history survives device removal
  viewer_name      TEXT NOT NULL,
  status           TEXT NOT NULL CHECK (status IN ('pending','accepted','active','ended','denied','expired')),
  transport        TEXT CHECK (transport IN ('lan','p2p','relay')),
  permissions_json TEXT NOT NULL DEFAULT '{}',
  auto_approved    INTEGER NOT NULL DEFAULT 0,
  requested_at     INTEGER NOT NULL,
  accepted_at      INTEGER,
  ended_at         INTEGER,
  end_reason       TEXT
);
CREATE INDEX idx_sessions_user_time ON connection_sessions(user_id, requested_at DESC);

CREATE TABLE transfers (
  id               TEXT PRIMARY KEY,
  session_id       TEXT NOT NULL REFERENCES connection_sessions(id) ON DELETE CASCADE,
  direction        TEXT NOT NULL CHECK (direction IN ('upload','download')), -- upload = viewer -> host
  name             TEXT NOT NULL,
  size             INTEGER NOT NULL CHECK (size >= 0),
  bytes_done       INTEGER NOT NULL DEFAULT 0,
  status           TEXT NOT NULL CHECK (status IN ('in_progress','completed','failed','cancelled')),
  sha256_sender    TEXT,
  sha256_receiver  TEXT,
  error            TEXT,
  created_at       INTEGER NOT NULL,
  updated_at       INTEGER NOT NULL
);
CREATE INDEX idx_transfers_session ON transfers(session_id);

CREATE TABLE audit_log (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  user_id     TEXT,
  device_id   TEXT,
  event       TEXT NOT NULL,
  detail_json TEXT NOT NULL DEFAULT '{}',
  ip          TEXT NOT NULL DEFAULT '',
  created_at  INTEGER NOT NULL
);
CREATE INDEX idx_audit_user_time ON audit_log(user_id, created_at DESC);
