'use strict';
const { iso } = require('./util');

class Audit {
  constructor(db, log = () => {}) {
    this.db = db;
    this.log = log;
  }
  /** Append-only. Never put secrets (passwords, tokens) in `detail`. */
  record(event, { userId = null, deviceId = null, ip = '', detail = {} } = {}) {
    try {
      this.db.run(
        'INSERT INTO audit_log(user_id, device_id, event, detail_json, ip, created_at) VALUES (?,?,?,?,?,?)',
        userId, deviceId, event, JSON.stringify(detail), ip, Date.now()
      );
    } catch (e) {
      this.log('error', 'audit write failed', { event, err: e.message });
    }
  }
  list(userId, limit = 100) {
    const n = Math.min(Math.max(Number(limit) || 100, 1), 500);
    return this.db
      .all('SELECT id, device_id, event, detail_json, ip, created_at FROM audit_log WHERE user_id = ? ORDER BY id DESC LIMIT ?', userId, n)
      .map((r) => ({ id: r.id, deviceId: r.device_id, event: r.event, detail: JSON.parse(r.detail_json), ip: r.ip, at: iso(r.created_at) }));
  }
}
module.exports = { Audit };
