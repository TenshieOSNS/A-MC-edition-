-- 002: devices (Windows hosts and Android viewers) and per-host viewer grants
CREATE TABLE devices (
  id                  TEXT PRIMARY KEY,
  user_id             TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  kind                TEXT NOT NULL CHECK (kind IN ('host','viewer')),
  install_id          TEXT NOT NULL,
  name                TEXT NOT NULL,
  platform            TEXT NOT NULL,
  os_version          TEXT NOT NULL DEFAULT '',
  app_version         TEXT NOT NULL DEFAULT '',
  token_hash          TEXT NOT NULL UNIQUE,         -- SHA-256 of the device credential
  status              TEXT NOT NULL DEFAULT 'authorized' CHECK (status IN ('authorized','disabled')),
  -- Host-reported policy (the host app enforces it; the server records it for display/audit)
  unattended_enabled  INTEGER NOT NULL DEFAULT 0,
  approval_mode       TEXT NOT NULL DEFAULT 'always' CHECK (approval_mode IN ('always','new_devices','unattended')),
  file_transfer_enabled INTEGER NOT NULL DEFAULT 1,
  clipboard_enabled   INTEGER NOT NULL DEFAULT 1,
  last_seen_at        INTEGER,
  created_at          INTEGER NOT NULL,
  UNIQUE (user_id, install_id)
);
CREATE INDEX idx_devices_user ON devices(user_id);

-- A host's remembered approval of a specific viewer device.
CREATE TABLE device_grants (
  host_device_id   TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
  viewer_device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
  permissions_json TEXT NOT NULL,
  created_at       INTEGER NOT NULL,
  PRIMARY KEY (host_device_id, viewer_device_id)
);
