'use strict';
const sec = require('./security');
const { HttpError, bad, notFound, uuid, iso, cleanText } = require('./util');

const PLATFORMS = new Set(['windows', 'android', 'linux', 'macos', 'ios', 'other']);
const APPROVAL_MODES = new Set(['always', 'new_devices', 'unattended']);

class DeviceService {
  constructor({ db, cfg, audit, hooks = {} }) {
    this.db = db;
    this.cfg = cfg;
    this.audit = audit;
    this.hooks = hooks; // { onDeviceRemoved(deviceId), onDeviceDisabled(deviceId), isOnline(deviceId) }
  }

  view(d) {
    return {
      id: d.id,
      kind: d.kind,
      name: d.name,
      platform: d.platform,
      osVersion: d.os_version,
      appVersion: d.app_version,
      status: d.status,
      online: this.hooks.isOnline?.(d.id) ?? false,
      lastSeen: iso(d.last_seen_at),
      createdAt: iso(d.created_at),
      ...(d.kind === 'host' ? {
        policy: {
          unattendedEnabled: !!d.unattended_enabled,
          approvalMode: d.approval_mode,
          fileTransferEnabled: !!d.file_transfer_enabled,
          clipboardEnabled: !!d.clipboard_enabled,
        },
      } : {}),
    };
  }

  /**
   * Idempotent per (account, installId): logging in again on the same install returns the same
   * device row with a freshly rotated device credential (the old one stops working).
   */
  register(userId, body, ip) {
    const kind = body.kind;
    if (kind !== 'host' && kind !== 'viewer') throw bad('invalid_kind', "kind must be 'host' or 'viewer'");
    const name = cleanText(body.name, 'name', { max: 64 });
    const platform = String(body.platform ?? 'other').toLowerCase();
    if (!PLATFORMS.has(platform)) throw bad('invalid_platform', 'Unknown platform');
    const installId = cleanText(body.installId, 'installId', { min: 8, max: 128 });
    const osVersion = cleanText(body.osVersion ?? '', 'osVersion', { min: 0, max: 64, optional: true }) ?? '';
    const appVersion = cleanText(body.appVersion ?? '', 'appVersion', { min: 0, max: 32, optional: true }) ?? '';
    const token = sec.randomToken(32);
    const tokenHash = sec.sha256Hex(token);
    const now = Date.now();

    const existing = this.db.get('SELECT * FROM devices WHERE user_id = ? AND install_id = ?', userId, installId);
    if (existing) {
      if (existing.kind !== kind) throw new HttpError(409, 'kind_mismatch', 'This install is already registered as a different device kind');
      this.db.run('UPDATE devices SET token_hash = ?, platform = ?, os_version = ?, app_version = ? WHERE id = ?',
        tokenHash, platform, osVersion, appVersion, existing.id);
      this.hooks.onDeviceCredentialRotated?.(existing.id);
      this.audit.record('device_reregistered', { userId, deviceId: existing.id, ip });
      return { device: this.view(this.db.get('SELECT * FROM devices WHERE id = ?', existing.id)), deviceToken: token, created: false };
    }
    const count = this.db.get('SELECT COUNT(*) AS n FROM devices WHERE user_id = ?', userId).n;
    if (count >= this.cfg.maxDevicesPerUser) throw new HttpError(409, 'device_limit', 'Device limit reached; remove an unused device first');
    const id = uuid();
    this.db.run(
      `INSERT INTO devices(id, user_id, kind, install_id, name, platform, os_version, app_version, token_hash, created_at)
       VALUES (?,?,?,?,?,?,?,?,?,?)`,
      id, userId, kind, installId, name, platform, osVersion, appVersion, tokenHash, now
    );
    this.audit.record('device_registered', { userId, deviceId: id, ip, detail: { kind, platform, name } });
    return { device: this.view(this.db.get('SELECT * FROM devices WHERE id = ?', id)), deviceToken: token, created: true };
  }

  list(userId, kind) {
    const rows = kind
      ? this.db.all('SELECT * FROM devices WHERE user_id = ? AND kind = ? ORDER BY name COLLATE NOCASE', userId, kind)
      : this.db.all('SELECT * FROM devices WHERE user_id = ? ORDER BY kind, name COLLATE NOCASE', userId);
    return rows.map((d) => this.view(d));
  }

  /** Owner-scoped lookup. A device id belonging to another account is indistinguishable from a missing one. */
  getOwned(userId, id) {
    const d = this.db.get('SELECT * FROM devices WHERE id = ? AND user_id = ?', String(id), userId);
    if (!d) throw notFound('Device not found');
    return d;
  }

  update(userId, id, body, ip) {
    const d = this.getOwned(userId, id);
    const name = cleanText(body.name, 'name', { max: 64, optional: true }) ?? d.name;
    let status = d.status;
    if (body.status !== undefined) {
      if (body.status !== 'authorized' && body.status !== 'disabled') throw bad('invalid_status', "status must be 'authorized' or 'disabled'");
      status = body.status;
    }
    this.db.run('UPDATE devices SET name = ?, status = ? WHERE id = ?', name, status, d.id);
    if (name !== d.name) this.audit.record('device_renamed', { userId, deviceId: d.id, ip, detail: { from: d.name, to: name } });
    if (status !== d.status) {
      this.audit.record(status === 'disabled' ? 'device_disabled' : 'device_enabled', { userId, deviceId: d.id, ip });
      if (status === 'disabled') this.hooks.onDeviceDisabled?.(d.id);
    }
    return this.view(this.db.get('SELECT * FROM devices WHERE id = ?', d.id));
  }

  remove(userId, id, ip) {
    const d = this.getOwned(userId, id);
    this.hooks.onDeviceRemoved?.(d.id); // close sockets / end sessions first
    this.db.run('DELETE FROM devices WHERE id = ?', d.id);
    this.audit.record('device_removed', { userId, deviceId: d.id, ip, detail: { name: d.name, kind: d.kind } });
  }

  /** Device credential -> device row (authorized only). */
  authenticateToken(token) {
    if (typeof token !== 'string' || token.length < 20 || token.length > 200) return null;
    const d = this.db.get('SELECT * FROM devices WHERE token_hash = ?', sec.sha256Hex(token));
    return d && d.status === 'authorized' ? d : null;
  }

  touch(id, now = Date.now()) {
    this.db.run('UPDATE devices SET last_seen_at = ? WHERE id = ?', now, id);
  }

  /** Host reports its own policy over the signaling socket. */
  setPolicy(id, p) {
    const d = this.db.get('SELECT * FROM devices WHERE id = ?', id);
    if (!d || d.kind !== 'host') return null;
    const approval = p.approvalMode !== undefined ? p.approvalMode : d.approval_mode;
    if (!APPROVAL_MODES.has(approval)) throw bad('invalid_policy', 'Unknown approvalMode');
    const flag = (v, cur) => (v === undefined ? cur : v ? 1 : 0);
    const unattended = flag(p.unattendedEnabled, d.unattended_enabled);
    // Unattended auto-accept only makes sense together with the 'unattended' approval mode.
    this.db.run(
      'UPDATE devices SET approval_mode = ?, unattended_enabled = ?, file_transfer_enabled = ?, clipboard_enabled = ? WHERE id = ?',
      approval, unattended, flag(p.fileTransferEnabled, d.file_transfer_enabled), flag(p.clipboardEnabled, d.clipboard_enabled), id
    );
    this.audit.record('host_policy_changed', { userId: d.user_id, deviceId: id, detail: { approvalMode: approval, unattendedEnabled: !!unattended } });
    return this.db.get('SELECT * FROM devices WHERE id = ?', id);
  }

  // ---- per-host viewer grants ("remember this device") ----
  getGrant(hostId, viewerId) {
    const g = this.db.get('SELECT * FROM device_grants WHERE host_device_id = ? AND viewer_device_id = ?', hostId, viewerId);
    return g ? { ...g, permissions: JSON.parse(g.permissions_json) } : null;
  }
  putGrant(hostId, viewerId, permissions) {
    this.db.run(
      `INSERT INTO device_grants(host_device_id, viewer_device_id, permissions_json, created_at) VALUES (?,?,?,?)
       ON CONFLICT(host_device_id, viewer_device_id) DO UPDATE SET permissions_json = excluded.permissions_json`,
      hostId, viewerId, JSON.stringify(permissions), Date.now()
    );
  }
  listGrants(userId, hostId) {
    this.getOwned(userId, hostId);
    return this.db.all(
      `SELECT g.viewer_device_id, g.permissions_json, g.created_at, v.name AS viewer_name
       FROM device_grants g JOIN devices v ON v.id = g.viewer_device_id WHERE g.host_device_id = ?`, hostId
    ).map((g) => ({ viewerDeviceId: g.viewer_device_id, viewerName: g.viewer_name, permissions: JSON.parse(g.permissions_json), createdAt: iso(g.created_at) }));
  }
  revokeGrant(userId, hostId, viewerId, ip) {
    this.getOwned(userId, hostId);
    const r = this.db.run('DELETE FROM device_grants WHERE host_device_id = ? AND viewer_device_id = ?', hostId, String(viewerId));
    if (!r.changes) throw notFound('Grant not found');
    this.audit.record('grant_revoked', { userId, deviceId: hostId, ip, detail: { viewerDeviceId: viewerId } });
    this.hooks.onGrantRevoked?.(hostId, String(viewerId));
  }
}

module.exports = { DeviceService, APPROVAL_MODES };
