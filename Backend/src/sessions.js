'use strict';
const { uuid, iso } = require('./util');

const PERMS = ['input', 'clipboard', 'files'];
/** Normalise to { input, clipboard, files } booleans. */
function normPerms(p = {}) {
  const out = {};
  for (const k of PERMS) out[k] = p[k] === true;
  return out;
}
const andPerms = (a, b) => Object.fromEntries(PERMS.map((k) => [k, !!(a[k] && b[k])]));

class SessionService {
  constructor({ db, audit }) {
    this.db = db;
    this.audit = audit;
  }

  view(s) {
    return {
      id: s.id,
      hostDeviceId: s.host_device_id,
      viewerDeviceId: s.viewer_device_id,
      hostName: s.host_name,
      viewerName: s.viewer_name,
      status: s.status,
      transport: s.transport,
      permissions: JSON.parse(s.permissions_json),
      autoApproved: !!s.auto_approved,
      requestedAt: iso(s.requested_at),
      acceptedAt: iso(s.accepted_at),
      endedAt: iso(s.ended_at),
      endReason: s.end_reason,
      durationSec: s.accepted_at && s.ended_at ? Math.round((s.ended_at - s.accepted_at) / 1000) : null,
    };
  }

  get(id) { return this.db.get('SELECT * FROM connection_sessions WHERE id = ?', String(id)); }

  create({ userId, host, viewer, requested, ip }) {
    const id = uuid();
    this.db.run(
      `INSERT INTO connection_sessions(id, user_id, host_device_id, viewer_device_id, host_name, viewer_name, status, permissions_json, requested_at)
       VALUES (?,?,?,?,?,?, 'pending', ?, ?)`,
      id, userId, host.id, viewer.id, host.name, viewer.name, JSON.stringify(normPerms(requested)), Date.now()
    );
    this.audit.record('session_requested', { userId, deviceId: viewer.id, ip, detail: { sessionId: id, hostDeviceId: host.id } });
    return this.get(id);
  }

  accept(id, permissions, auto) {
    const s = this.get(id);
    this.db.run("UPDATE connection_sessions SET status='accepted', permissions_json=?, auto_approved=?, accepted_at=? WHERE id=? AND status='pending'",
      JSON.stringify(normPerms(permissions)), auto ? 1 : 0, Date.now(), id);
    this.audit.record('session_accepted', { userId: s.user_id, deviceId: s.host_device_id, detail: { sessionId: id, auto: !!auto, permissions: normPerms(permissions) } });
    return this.get(id);
  }

  deny(id, reason) {
    const s = this.get(id);
    this.db.run("UPDATE connection_sessions SET status='denied', ended_at=?, end_reason=? WHERE id=? AND status='pending'", Date.now(), reason || 'denied', id);
    this.audit.record('session_denied', { userId: s.user_id, deviceId: s.host_device_id, detail: { sessionId: id, reason } });
    return this.get(id);
  }

  expire(id) {
    const s = this.get(id);
    this.db.run("UPDATE connection_sessions SET status='expired', ended_at=?, end_reason='no_response' WHERE id=? AND status='pending'", Date.now(), id);
    this.audit.record('session_expired', { userId: s.user_id, detail: { sessionId: id } });
  }

  activate(id) {
    this.db.run("UPDATE connection_sessions SET status='active' WHERE id=? AND status='accepted'", id);
  }

  setTransport(id, transport) {
    if (!['lan', 'p2p', 'relay'].includes(transport)) return false;
    this.db.run('UPDATE connection_sessions SET transport=? WHERE id=?', transport, id);
    return true;
  }

  end(id, reason) {
    const s = this.get(id);
    if (!s || s.status === 'ended' || s.status === 'denied' || s.status === 'expired') return false;
    this.db.run("UPDATE connection_sessions SET status='ended', ended_at=?, end_reason=? WHERE id=?", Date.now(), reason || 'ended', id);
    // Anything still running dies with the session.
    this.db.run("UPDATE transfers SET status='cancelled', error='session_ended', updated_at=? WHERE session_id=? AND status='in_progress'", Date.now(), id);
    this.audit.record('session_ended', { userId: s.user_id, detail: { sessionId: id, reason } });
    return true;
  }

  /** Sessions that are live and involve this device (used on disconnect / removal). */
  liveForDevice(deviceId) {
    return this.db.all(
      "SELECT * FROM connection_sessions WHERE (host_device_id = ? OR viewer_device_id = ?) AND status IN ('pending','accepted','active')",
      deviceId, deviceId
    );
  }

  history(userId, { limit = 50, before } = {}) {
    const n = Math.min(Math.max(Number(limit) || 50, 1), 200);
    const rows = before
      ? this.db.all('SELECT * FROM connection_sessions WHERE user_id = ? AND requested_at < ? ORDER BY requested_at DESC LIMIT ?', userId, Date.parse(before) || 0, n)
      : this.db.all('SELECT * FROM connection_sessions WHERE user_id = ? ORDER BY requested_at DESC LIMIT ?', userId, n);
    return rows.map((s) => this.view(s));
  }

  // ---- file transfer coordination (bytes flow over the WebRTC data channel, never through the server) ----
  startTransfer(session, { direction, name, size }) {
    const id = uuid();
    const now = Date.now();
    this.db.run(
      "INSERT INTO transfers(id, session_id, direction, name, size, status, created_at, updated_at) VALUES (?,?,?,?,?, 'in_progress', ?, ?)",
      id, session.id, direction, name, size, now, now
    );
    this.audit.record('transfer_started', { userId: session.user_id, detail: { sessionId: session.id, transferId: id, direction, name, size } });
    return this.getTransfer(id);
  }
  getTransfer(id) { return this.db.get('SELECT * FROM transfers WHERE id = ?', String(id)); }

  progress(id, bytes) {
    this.db.run("UPDATE transfers SET bytes_done = MIN(?, size), updated_at = ? WHERE id = ? AND status = 'in_progress'", bytes, Date.now(), id);
  }

  /**
   * Each side reports the SHA-256 of what it sent/received. The transfer only becomes `completed`
   * when both reports exist and match (and byte counts equal the announced size).
   */
  report(id, role, { sha256, bytes }) {
    const t = this.getTransfer(id);
    if (!t || t.status !== 'in_progress') return t;
    const senderRole = t.direction === 'upload' ? 'viewer' : 'host';
    const col = role === senderRole ? 'sha256_sender' : 'sha256_receiver';
    this.db.run(`UPDATE transfers SET ${col} = ?, bytes_done = ?, updated_at = ? WHERE id = ?`, sha256, bytes, Date.now(), id);
    const cur = this.getTransfer(id);
    if (cur.sha256_sender && cur.sha256_receiver) {
      const ok = cur.sha256_sender === cur.sha256_receiver && cur.bytes_done === cur.size;
      this.db.run('UPDATE transfers SET status = ?, error = ?, updated_at = ? WHERE id = ?',
        ok ? 'completed' : 'failed', ok ? null : (cur.sha256_sender !== cur.sha256_receiver ? 'integrity_mismatch' : 'size_mismatch'), Date.now(), id);
      const s = this.get(cur.session_id);
      this.audit.record(ok ? 'transfer_completed' : 'transfer_failed', { userId: s.user_id, detail: { transferId: id, sessionId: s.id } });
    }
    return this.getTransfer(id);
  }

  cancelTransfer(id, reason = 'cancelled') {
    this.db.run("UPDATE transfers SET status='cancelled', error=?, updated_at=? WHERE id=? AND status='in_progress'", reason, Date.now(), id);
    return this.getTransfer(id);
  }
  failTransfer(id, error) {
    this.db.run("UPDATE transfers SET status='failed', error=?, updated_at=? WHERE id=? AND status='in_progress'", String(error).slice(0, 100), Date.now(), id);
    return this.getTransfer(id);
  }

  transferView(t) {
    return { id: t.id, sessionId: t.session_id, direction: t.direction, name: t.name, size: t.size, bytesDone: t.bytes_done,
      status: t.status, error: t.error, createdAt: iso(t.created_at), updatedAt: iso(t.updated_at) };
  }
  listTransfers(userId, { sessionId, limit = 100 } = {}) {
    const n = Math.min(Math.max(Number(limit) || 100, 1), 500);
    const rows = sessionId
      ? this.db.all('SELECT t.* FROM transfers t JOIN connection_sessions s ON s.id = t.session_id WHERE s.user_id = ? AND t.session_id = ? ORDER BY t.created_at DESC LIMIT ?', userId, sessionId, n)
      : this.db.all('SELECT t.* FROM transfers t JOIN connection_sessions s ON s.id = t.session_id WHERE s.user_id = ? ORDER BY t.created_at DESC LIMIT ?', userId, n);
    return rows.map((t) => this.transferView(t));
  }
}

module.exports = { SessionService, normPerms, andPerms };
