'use strict';
/**
 * Signaling hub: presence, session negotiation and SDP/ICE relay between a user's own devices.
 *
 * Trust model
 *  - Hosts (Windows PCs) authenticate with a per-device credential; viewers (Android) with a
 *    short-lived access token plus their registered viewer device id.
 *  - A viewer can only address hosts of the SAME account.
 *  - SDP/ICE are relayed only after the HOST has accepted the session. The server cannot
 *    accept on the host's behalf; 'auto' acceptance is checked against the policy the host reported.
 *  - Media/input/file bytes never pass through this server; it only coordinates.
 */
const { andPerms, normPerms } = require('../../Backend/src/sessions');

class SigError extends Error {
  constructor(code, message, fatalCode) {
    super(message);
    this.code = code;
    this.fatalCode = fatalCode;
  }
}

const MAX_CONCURRENT_TRANSFERS = 4;
const SHA256_RE = /^[0-9a-f]{64}$/;

function str(v, field, { max = 256, min = 1 } = {}) {
  if (typeof v !== 'string' || v.length < min || v.length > max) throw new SigError('bad_message', `${field} is invalid`);
  return v;
}

class Hub {
  constructor({ cfg, auth, devices, sessions, audit, iceFor, log = () => {} }) {
    Object.assign(this, { cfg, auth, devices, sessions, audit, iceFor, log });
    this.hosts = new Map();    // hostDeviceId -> Peer
    this.viewers = new Map();  // viewerDeviceId -> Peer
    this.pendingTimers = new Map();
    this.graceTimers = new Map();
    this.peers = new Set();    // every attached socket, authenticated or not
    this.pingTimer = setInterval(() => this._pingAll(), cfg.ws.pingIntervalMs);
    this.pingTimer.unref();
    this.closed = false;
  }

  isOnline(deviceId) { return this.hosts.has(deviceId) || this.viewers.has(deviceId); }
  stats() { return { hosts: this.hosts.size, viewers: this.viewers.size }; }

  // ------------------------------------------------------------------ connection lifecycle
  attach(conn, ip = '') {
    const peer = {
      conn, ip, role: null, userId: null, deviceId: null, sid: null, exp: 0, authed: false,
      replaced: false, bucket: 200, bucketAt: Date.now(), expTimer: null, lastTouch: 0,
    };
    this.peers.add(peer);
    peer.authTimer = setTimeout(() => conn.close(4408, 'auth_timeout'), this.cfg.ws.authTimeoutMs);
    peer.authTimer.unref();
    conn.on('message', (text) => this._onMessage(peer, text));
    conn.on('binary', () => conn.close(1003, 'binary_not_supported'));
    conn.on('close', () => this._onClose(peer));
    return peer;
  }

  _send(peer, msg) { return peer.conn.send(JSON.stringify(msg)); }
  _err(peer, code, message, ref) { this._send(peer, { type: 'error', code, message, ...(ref ? { ref } : {}) }); }

  _onMessage(peer, text) {
    peer.conn.isAlive = true;
    const now = Date.now();
    peer.bucket = Math.min(200, peer.bucket + ((now - peer.bucketAt) / 1000) * 100) - 1;
    peer.bucketAt = now;
    if (peer.bucket < 0) return peer.conn.close(4429, 'rate_limited');

    let msg;
    try {
      msg = JSON.parse(text);
    } catch {
      return this._err(peer, 'bad_message', 'Invalid JSON');
    }
    if (!msg || typeof msg !== 'object' || typeof msg.type !== 'string') return this._err(peer, 'bad_message', 'Missing type');
    try {
      if (!peer.authed) {
        if (msg.type !== 'auth') throw new SigError('unauthenticated', 'Send auth first', 4401);
        return this._handleAuth(peer, msg);
      }
      this._dispatch(peer, msg);
    } catch (e) {
      if (e instanceof SigError) {
        this._err(peer, e.code, e.message, msg.id);
        if (e.fatalCode) peer.conn.close(e.fatalCode, e.code);
      } else if (e && e.status) { // HttpError from services (not found, bad input)
        this._err(peer, e.code || 'error', e.message, msg.id);
      } else {
        this.log('error', 'signaling handler failure', { type: msg.type, err: e?.stack || String(e) });
        this._err(peer, 'internal', 'Internal error', msg.id);
      }
    }
  }

  _handleAuth(peer, msg) {
    let role;
    let device;
    let userId;
    if (typeof msg.deviceToken === 'string') {
      device = this.devices.authenticateToken(msg.deviceToken);
      if (!device || device.kind !== 'host') throw new SigError('auth_failed', 'Invalid device credential', 4403);
      role = 'host';
      userId = device.user_id;
    } else {
      let a;
      try {
        a = this.auth.authenticate(msg.token);
      } catch {
        throw new SigError('auth_failed', 'Invalid or expired token', 4401);
      }
      try {
        device = this.devices.getOwned(a.user.id, str(msg.deviceId, 'deviceId'));
      } catch {
        throw new SigError('auth_failed', 'Unknown viewer device', 4403);
      }
      if (device.kind !== 'viewer' || device.status !== 'authorized') throw new SigError('auth_failed', 'Device not allowed', 4403);
      role = 'viewer';
      userId = a.user.id;
      peer.sid = a.sid;
      peer.exp = a.exp;
    }
    clearTimeout(peer.authTimer);
    Object.assign(peer, { role, userId, deviceId: device.id, authed: true });

    const map = role === 'host' ? this.hosts : this.viewers;
    const old = map.get(device.id);
    if (old && old !== peer) {
      old.replaced = true;
      old.conn.close(4409, 'replaced_by_new_connection');
    }
    map.set(device.id, peer);
    this.devices.touch(device.id);
    peer.lastTouch = Date.now();
    if (role === 'viewer') this._armExpiry(peer);

    this._send(peer, { type: 'auth_ok', role, deviceId: device.id, serverTime: new Date().toISOString(),
      ...(peer.exp ? { tokenExpiresAt: new Date(peer.exp * 1000).toISOString() } : {}) });
    if (role === 'host') {
      this._broadcastStatus(userId, device.id, true);
    } else {
      const hosts = this.devices.list(userId, 'host').map((h) => ({ deviceId: h.id, online: h.online, lastSeen: h.lastSeen }));
      this._send(peer, { type: 'presence', hosts });
    }
  }

  _armExpiry(peer) {
    clearTimeout(peer.expTimer);
    const ms = Math.max(0, peer.exp * 1000 - Date.now());
    peer.expTimer = setTimeout(() => peer.conn.close(4401, 'token_expired'), ms);
    peer.expTimer.unref();
  }

  _onClose(peer) {
    this.peers.delete(peer);
    clearTimeout(peer.authTimer);
    clearTimeout(peer.expTimer);
    if (!peer.authed) return;
    const map = peer.role === 'host' ? this.hosts : this.viewers;
    const wasCurrent = map.get(peer.deviceId) === peer;
    if (wasCurrent) {
      map.delete(peer.deviceId);
      this.devices.touch(peer.deviceId);
      if (peer.role === 'host') this._broadcastStatus(peer.userId, peer.deviceId, false);
    }
    if (peer.replaced || this.closed) return;
    for (const s of this.sessions.liveForDevice(peer.deviceId)) {
      const other = this._counterpart(s, peer.role);
      if (s.status === 'pending') {
        this._expire(s, 'peer_lost');
      } else {
        if (other) this._send(other, { type: 'peer_lost', sessionId: s.id, role: peer.role, graceMs: this.cfg.ws.resumeGraceMs });
        const key = `${s.id}:${peer.role}`;
        clearTimeout(this.graceTimers.get(key));
        const t = setTimeout(() => {
          this.graceTimers.delete(key);
          this._endSession(s.id, 'peer_lost', peer.role);
        }, this.cfg.ws.resumeGraceMs);
        t.unref();
        this.graceTimers.set(key, t);
      }
    }
  }

  _pingAll() {
    for (const map of [this.hosts, this.viewers]) {
      for (const peer of map.values()) {
        if (!peer.conn.isAlive) { peer.conn.terminate(); continue; }
        peer.conn.isAlive = false;
        peer.conn.ping();
        const now = Date.now();
        if (now - peer.lastTouch > 60_000) { this.devices.touch(peer.deviceId, now); peer.lastTouch = now; }
      }
    }
  }

  // ------------------------------------------------------------------ helpers
  _counterpart(session, myRole) {
    return myRole === 'host' ? this.viewers.get(session.viewer_device_id) : this.hosts.get(session.host_device_id);
  }

  _broadcastStatus(userId, deviceId, online) {
    const d = this.devices.db.get('SELECT last_seen_at FROM devices WHERE id = ?', deviceId);
    for (const v of this.viewers.values()) {
      if (v.userId === userId) this._send(v, { type: 'device_status', deviceId, online, lastSeen: d?.last_seen_at ? new Date(d.last_seen_at).toISOString() : null });
    }
  }

  _mySession(peer, sessionId, { statuses } = {}) {
    const s = this.sessions.get(str(sessionId, 'sessionId', { max: 64 }));
    const mine = s && (peer.role === 'host' ? s.host_device_id === peer.deviceId : s.viewer_device_id === peer.deviceId);
    if (!mine || s.user_id !== peer.userId) throw new SigError('session_not_found', 'Unknown session');
    if (statuses && !statuses.includes(s.status)) throw new SigError('bad_session_state', `Session is ${s.status}`);
    return s;
  }

  _expire(session, reason) {
    clearTimeout(this.pendingTimers.get(session.id));
    this.pendingTimers.delete(session.id);
    this.sessions.expire(session.id);
    for (const role of ['host', 'viewer']) {
      const p = role === 'host' ? this.hosts.get(session.host_device_id) : this.viewers.get(session.viewer_device_id);
      if (p) this._send(p, { type: 'session_expired', sessionId: session.id, reason });
    }
  }

  _endSession(sessionId, reason, by) {
    for (const r of ['host', 'viewer']) {
      clearTimeout(this.graceTimers.get(`${sessionId}:${r}`));
      this.graceTimers.delete(`${sessionId}:${r}`);
    }
    clearTimeout(this.pendingTimers.get(sessionId));
    this.pendingTimers.delete(sessionId);
    const s = this.sessions.get(sessionId);
    if (!s || !this.sessions.end(sessionId, reason)) return false;
    for (const p of [this.hosts.get(s.host_device_id), this.viewers.get(s.viewer_device_id)]) {
      if (p) this._send(p, { type: 'session_ended', sessionId, reason, by });
    }
    return true;
  }

  // ------------------------------------------------------------------ message dispatch
  _dispatch(peer, msg) {
    switch (msg.type) {
      case 'ping': return this._send(peer, { type: 'pong', t: msg.t ?? null });
      case 'auth_refresh': return this._authRefresh(peer, msg);
      case 'connect_request': return this._connectRequest(peer, msg);
      case 'session_accept': return this._accept(peer, msg);
      case 'session_deny': return this._deny(peer, msg);
      case 'offer': case 'answer': case 'ice': return this._relay(peer, msg);
      case 'session_update': return this._update(peer, msg);
      case 'end_session': return this._end(peer, msg);
      case 'resume_session': return this._resume(peer, msg);
      case 'host_status': return this._hostStatus(peer, msg);
      case 'transfer_start': return this._transferStart(peer, msg);
      case 'transfer_progress': case 'transfer_report': case 'transfer_cancel': return this._transferMsg(peer, msg);
      default: throw new SigError('unknown_type', `Unknown message type '${String(msg.type).slice(0, 40)}'`);
    }
  }

  _authRefresh(peer, msg) {
    if (peer.role !== 'viewer') throw new SigError('not_allowed', 'Only viewers use access tokens');
    let a;
    try {
      a = this.auth.authenticate(msg.token);
    } catch {
      throw new SigError('auth_failed', 'Invalid or expired token', 4401);
    }
    if (a.sid !== peer.sid) throw new SigError('auth_failed', 'Token belongs to another session', 4403);
    peer.exp = a.exp;
    this._armExpiry(peer);
    this._send(peer, { type: 'auth_refreshed', tokenExpiresAt: new Date(a.exp * 1000).toISOString() });
  }

  _connectRequest(peer, msg) {
    if (peer.role !== 'viewer') throw new SigError('not_allowed', 'Only viewers can request a connection');
    const viewer = this.devices.getOwned(peer.userId, peer.deviceId);
    let host;
    try {
      host = this.devices.getOwned(peer.userId, str(msg.hostDeviceId, 'hostDeviceId', { max: 64 }));
    } catch {
      throw new SigError('host_not_found', 'No such computer on this account');
    }
    if (host.kind !== 'host') throw new SigError('host_not_found', 'No such computer on this account');
    if (host.status !== 'authorized') throw new SigError('host_disabled', 'This computer is disabled');
    const hostPeer = this.hosts.get(host.id);
    if (!hostPeer) throw new SigError('host_offline', 'The computer is offline');
    for (const live of this.sessions.liveForDevice(viewer.id)) this._endSession(live.id, 'superseded', 'server');

    const requested = normPerms(msg.permissions ?? { input: true, clipboard: false, files: false });
    const s = this.sessions.create({ userId: peer.userId, host, viewer, requested, ip: peer.ip });
    const grant = this.devices.getGrant(host.id, viewer.id);
    this._send(hostPeer, {
      type: 'session_request', sessionId: s.id,
      viewer: { deviceId: viewer.id, name: viewer.name, platform: viewer.platform },
      requested, knownDevice: !!grant, grantedPermissions: grant ? grant.permissions : null,
      expiresInMs: this.cfg.ws.pendingTimeoutMs,
    });
    this._send(peer, { type: 'session_pending', sessionId: s.id, hostDeviceId: host.id, id: msg.id });
    const t = setTimeout(() => {
      this.pendingTimers.delete(s.id);
      const cur = this.sessions.get(s.id);
      if (cur && cur.status === 'pending') this._expire(cur, 'no_response');
    }, this.cfg.ws.pendingTimeoutMs);
    t.unref();
    this.pendingTimers.set(s.id, t);
  }

  _autoAllowed(host, grant) {
    if (!grant) return false;
    if (host.approval_mode === 'unattended') return !!host.unattended_enabled;
    if (host.approval_mode === 'new_devices') return true;
    return false;
  }

  _accept(peer, msg) {
    if (peer.role !== 'host') throw new SigError('not_allowed', 'Only the host can accept');
    const s = this._mySession(peer, msg.sessionId, { statuses: ['pending'] });
    const host = this.devices.getOwned(peer.userId, peer.deviceId);
    const grant = this.devices.getGrant(host.id, s.viewer_device_id);
    const auto = msg.auto === true;
    if (auto && !this._autoAllowed(host, grant)) {
      throw new SigError('auto_not_permitted', 'Automatic acceptance is not enabled for this device');
    }
    // Effective permissions can only narrow: requested ∧ what the host chose ∧ host policy.
    const requested = JSON.parse(s.permissions_json);
    const chosen = normPerms(msg.permissions ?? requested);
    const policy = { input: true, files: !!host.file_transfer_enabled, clipboard: !!host.clipboard_enabled };
    const effective = andPerms(andPerms(requested, chosen), policy);
    if (msg.remember === true) {
      this.devices.putGrant(host.id, s.viewer_device_id, effective);
      this.audit.record('grant_created', { userId: peer.userId, deviceId: host.id, detail: { viewerDeviceId: s.viewer_device_id } });
    }
    clearTimeout(this.pendingTimers.get(s.id));
    this.pendingTimers.delete(s.id);
    this.sessions.accept(s.id, effective, auto);
    const ice = this.iceFor(peer.userId);
    const out = { type: 'session_accepted', sessionId: s.id, hostDeviceId: host.id, permissions: effective, autoApproved: auto, ice };
    this._send(peer, out);
    const v = this.viewers.get(s.viewer_device_id);
    if (v) this._send(v, out);
  }

  _deny(peer, msg) {
    if (peer.role !== 'host') throw new SigError('not_allowed', 'Only the host can deny');
    const s = this._mySession(peer, msg.sessionId, { statuses: ['pending'] });
    const reason = typeof msg.reason === 'string' ? msg.reason.slice(0, 100) : 'denied';
    clearTimeout(this.pendingTimers.get(s.id));
    this.pendingTimers.delete(s.id);
    this.sessions.deny(s.id, reason);
    const v = this.viewers.get(s.viewer_device_id);
    if (v) this._send(v, { type: 'session_denied', sessionId: s.id, reason });
  }

  _relay(peer, msg) {
    const s = this._mySession(peer, msg.sessionId, { statuses: ['accepted', 'active'] });
    if (msg.type === 'offer' && peer.role !== 'viewer') throw new SigError('not_allowed', 'Only the viewer sends offers');
    if (msg.type === 'answer' && peer.role !== 'host') throw new SigError('not_allowed', 'Only the host sends answers');
    if (msg.data === undefined || msg.data === null || (typeof msg.data !== 'object' && typeof msg.data !== 'string')) {
      throw new SigError('bad_message', 'data is required');
    }
    const other = this._counterpart(s, peer.role);
    if (!other) throw new SigError('peer_offline', 'The other side is not connected');
    this._send(other, { type: msg.type, sessionId: s.id, from: peer.role, data: msg.data });
  }

  _update(peer, msg) {
    const s = this._mySession(peer, msg.sessionId, { statuses: ['accepted', 'active'] });
    if (msg.transport !== undefined && !this.sessions.setTransport(s.id, msg.transport)) {
      throw new SigError('bad_message', "transport must be 'lan', 'p2p' or 'relay'");
    }
    if (msg.state === 'connected') this.sessions.activate(s.id);
    const other = this._counterpart(s, peer.role);
    if (other) this._send(other, { type: 'session_update', sessionId: s.id, state: msg.state ?? null, transport: msg.transport ?? null });
  }

  _end(peer, msg) {
    const s = this._mySession(peer, msg.sessionId);
    const reason = typeof msg.reason === 'string' ? msg.reason.slice(0, 100) : 'ended';
    if (s.status === 'pending') {
      // Viewer cancelling before the host answered, or host dismissing the prompt.
      this.sessions.deny(s.id, peer.role === 'viewer' ? 'cancelled_by_viewer' : reason);
      clearTimeout(this.pendingTimers.get(s.id));
      this.pendingTimers.delete(s.id);
      const other = this._counterpart(s, peer.role);
      if (other) this._send(other, { type: 'session_ended', sessionId: s.id, reason: 'cancelled', by: peer.role });
      return;
    }
    this._endSession(s.id, reason, peer.role);
  }

  _resume(peer, msg) {
    const s = this._mySession(peer, msg.sessionId, { statuses: ['accepted', 'active'] });
    const key = `${s.id}:${peer.role}`;
    clearTimeout(this.graceTimers.get(key));
    this.graceTimers.delete(key);
    const other = this._counterpart(s, peer.role);
    this._send(peer, { type: 'session_resumed', sessionId: s.id, peerOnline: !!other, permissions: JSON.parse(s.permissions_json) });
    if (other) this._send(other, { type: 'peer_resumed', sessionId: s.id, role: peer.role });
  }

  _hostStatus(peer, msg) {
    if (peer.role !== 'host') throw new SigError('not_allowed', 'Only hosts report policy');
    const d = this.devices.setPolicy(peer.deviceId, msg);
    const policy = this.devices.view(d).policy;
    for (const v of this.viewers.values()) {
      if (v.userId === peer.userId) this._send(v, { type: 'device_policy', deviceId: peer.deviceId, policy });
    }
    this._send(peer, { type: 'host_status_ok', policy });
  }

  // ------------------------------------------------------------------ file transfer coordination
  _transferStart(peer, msg) {
    const s = this._mySession(peer, msg.sessionId, { statuses: ['accepted', 'active'] });
    if (!JSON.parse(s.permissions_json).files) throw new SigError('files_not_permitted', 'File transfer is not permitted for this session');
    const host = this.devices.db.get('SELECT file_transfer_enabled FROM devices WHERE id = ?', s.host_device_id);
    if (!host || !host.file_transfer_enabled) throw new SigError('files_not_permitted', 'File transfer is disabled on this computer');
    if (msg.direction !== 'upload' && msg.direction !== 'download') throw new SigError('bad_message', "direction must be 'upload' or 'download'");
    const name = str(msg.name, 'name', { max: 255 }).replace(/[\u0000-\u001f\u007f]/g, '');
    if (!Number.isSafeInteger(msg.size) || msg.size < 0) throw new SigError('bad_message', 'size must be a non-negative integer');
    const running = this.sessions.db.get("SELECT COUNT(*) AS n FROM transfers WHERE session_id = ? AND status = 'in_progress'", s.id).n;
    if (running >= MAX_CONCURRENT_TRANSFERS) throw new SigError('too_many_transfers', 'Too many concurrent transfers');
    const t = this.sessions.startTransfer(s, { direction: msg.direction, name, size: msg.size });
    const out = { type: 'transfer_started', ...this.sessions.transferView(t), id: undefined, transferId: t.id, ref: msg.id };
    delete out.id;
    this._send(peer, out);
    const other = this._counterpart(s, peer.role);
    if (other) this._send(other, out);
  }

  _transferMsg(peer, msg) {
    const t = this.sessions.getTransfer(str(msg.transferId, 'transferId', { max: 64 }));
    if (!t) throw new SigError('transfer_not_found', 'Unknown transfer');
    const s = this._mySession(peer, t.session_id);
    const other = this._counterpart(s, peer.role);
    if (msg.type === 'transfer_progress') {
      if (!Number.isSafeInteger(msg.bytes) || msg.bytes < 0) throw new SigError('bad_message', 'bytes is invalid');
      this.sessions.progress(t.id, msg.bytes);
      if (other) this._send(other, { type: 'transfer_progress', transferId: t.id, bytes: msg.bytes });
    } else if (msg.type === 'transfer_cancel') {
      const cur = this.sessions.cancelTransfer(t.id, `cancelled_by_${peer.role}`);
      const out = { type: 'transfer_update', ...this.sessions.transferView(cur), transferId: t.id };
      this._send(peer, out);
      if (other) this._send(other, out);
    } else {
      if (!SHA256_RE.test(String(msg.sha256))) throw new SigError('bad_message', 'sha256 must be 64 lowercase hex characters');
      if (!Number.isSafeInteger(msg.bytes) || msg.bytes < 0) throw new SigError('bad_message', 'bytes is invalid');
      const cur = this.sessions.report(t.id, peer.role, { sha256: msg.sha256, bytes: msg.bytes });
      const out = { type: 'transfer_update', ...this.sessions.transferView(cur), transferId: t.id };
      this._send(peer, out);
      if (other) this._send(other, out);
    }
  }

  // ------------------------------------------------------------------ revocation hooks (called by the REST layer)
  dropAuthSession(sid) {
    for (const p of this.viewers.values()) if (p.sid === sid) p.conn.close(4403, 'session_revoked');
  }

  removeDevice(deviceId, reason = 'device_removed') {
    for (const s of this.sessions.liveForDevice(deviceId)) this._endSession(s.id, reason, 'server');
    for (const map of [this.hosts, this.viewers]) {
      const p = map.get(deviceId);
      if (p) { p.replaced = true; p.conn.close(4403, reason); }
    }
  }

  revokeGrant(hostId, viewerId) {
    for (const s of this.sessions.liveForDevice(hostId)) {
      if (s.viewer_device_id === viewerId) this._endSession(s.id, 'access_revoked', 'host');
    }
  }

  rotateCredential(deviceId) {
    const p = this.hosts.get(deviceId);
    if (p) p.conn.close(4409, 'credential_rotated');
  }

  close() {
    this.closed = true;
    clearInterval(this.pingTimer);
    for (const t of [...this.pendingTimers.values(), ...this.graceTimers.values()]) clearTimeout(t);
    for (const p of this.peers) p.conn.close(1001, 'server_shutdown');
  }

  /** Hard-stop any socket that did not complete the close handshake (used after a shutdown grace period). */
  terminateAll() {
    for (const p of [...this.peers]) p.conn.terminate();
  }
}

module.exports = { Hub, SigError };
