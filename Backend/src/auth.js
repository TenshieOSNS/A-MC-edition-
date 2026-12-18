'use strict';
const fs = require('node:fs');
const path = require('node:path');
const sec = require('./security');
const { HttpError, bad, unauthorized, notFound, uuid, iso, normEmail, checkPassword, cleanText } = require('./util');

/** Default mailer: appends to <dataDir>/outbox.log. Development only — replace with a real SMTP/API mailer. */
function fileMailer(dataDir, log) {
  const file = path.join(dataDir, 'outbox.log');
  return {
    async send(msg) {
      fs.appendFileSync(file, JSON.stringify({ at: new Date().toISOString(), ...msg }) + '\n', { mode: 0o600 });
      log('info', 'mail written to outbox (no SMTP transport configured)', { to: msg.to, subject: msg.subject });
    },
  };
}

class AuthService {
  constructor({ db, cfg, audit, mailer, hooks = {}, log = () => {} }) {
    this.db = db;
    this.cfg = cfg;
    this.audit = audit;
    this.mailer = mailer;
    this.log = log;
    this.hooks = hooks; // { onSessionRevoked(sid), onUserSessionsRevoked(userId, exceptSid) }
  }

  userView(u) {
    return { id: u.id, email: u.email, displayName: u.display_name, createdAt: iso(u.created_at) };
  }

  _issue(user, sessionId, now = Date.now()) {
    const iat = Math.floor(now / 1000);
    const exp = iat + this.cfg.accessTtlSec;
    const accessToken = sec.signJwt({ sub: user.id, sid: sessionId, typ: 'access', iat, exp }, this.cfg.jwtSecret);
    const refreshToken = sec.randomToken(32);
    const refreshExp = now + this.cfg.refreshTtlSec * 1000;
    this.db.run(
      'INSERT INTO refresh_tokens(id, session_id, token_hash, expires_at, created_at) VALUES (?,?,?,?,?)',
      uuid(), sessionId, sec.sha256Hex(refreshToken), refreshExp, now
    );
    return {
      user: this.userView(user),
      sessionId,
      accessToken,
      accessTokenExpiresAt: iso(exp * 1000),
      refreshToken,
      refreshTokenExpiresAt: iso(refreshExp),
    };
  }

  _newSession(user, label, ip) {
    const sid = uuid();
    const now = Date.now();
    this.db.run(
      'INSERT INTO auth_sessions(id, user_id, label, ip, created_at, last_used_at) VALUES (?,?,?,?,?,?)',
      sid, user.id, label, ip, now, now
    );
    return sid;
  }

  async register({ email, password, displayName, label, ip }) {
    const e = normEmail(email);
    checkPassword(password, e);
    const name = cleanText(displayName ?? e.split('@')[0], 'displayName', { max: 64 });
    const lbl = cleanText(label ?? 'unknown', 'label', { max: 64, optional: true }) ?? 'unknown';
    const hash = await sec.hashPassword(password);
    const user = { id: uuid(), email: e, display_name: name, created_at: Date.now() };
    try {
      this.db.run(
        'INSERT INTO users(id, email, password_hash, display_name, created_at, updated_at) VALUES (?,?,?,?,?,?)',
        user.id, e, hash, name, user.created_at, user.created_at
      );
    } catch (err) {
      if (/UNIQUE/.test(err.message)) throw new HttpError(409, 'email_taken', 'An account with this email already exists');
      throw err;
    }
    const sid = this._newSession(user, lbl, ip);
    this.audit.record('account_registered', { userId: user.id, ip });
    return this._issue(user, sid);
  }

  async login({ email, password, label, ip }) {
    const e = typeof email === 'string' ? email.trim().toLowerCase() : '';
    if (typeof password !== 'string' || password.length > 256) throw unauthorized('Invalid email or password');
    const user = e ? this.db.get('SELECT * FROM users WHERE email = ?', e) : undefined;
    const ok = await sec.verifyPassword(password, user ? user.password_hash : await sec.dummyHash());
    if (!user || !ok) {
      this.audit.record('login_failed', { userId: user?.id ?? null, ip });
      throw unauthorized('Invalid email or password');
    }
    const lbl = cleanText(label ?? 'unknown', 'label', { max: 64, optional: true }) ?? 'unknown';
    const sid = this._newSession(user, lbl, ip);
    this.audit.record('login_success', { userId: user.id, ip, detail: { sessionId: sid, label: lbl } });
    return this._issue(user, sid);
  }

  /** Verify an access token and that its auth session is still live. Returns { user, sid, exp } or throws. */
  authenticate(token) {
    const claims = sec.verifyJwt(token, this.cfg.jwtSecret);
    if (!claims || claims.typ !== 'access' || !claims.sub || !claims.sid) throw unauthorized('Invalid or expired token');
    const s = this.db.get('SELECT revoked_at, last_used_at FROM auth_sessions WHERE id = ? AND user_id = ?', claims.sid, claims.sub);
    if (!s || s.revoked_at) throw unauthorized('Session has been revoked');
    const user = this.db.get('SELECT * FROM users WHERE id = ?', claims.sub);
    if (!user) throw unauthorized('Invalid or expired token');
    const now = Date.now();
    if (now - s.last_used_at > 60_000) this.db.run('UPDATE auth_sessions SET last_used_at = ? WHERE id = ?', now, claims.sid);
    return { user, sid: claims.sid, exp: claims.exp };
  }

  refresh({ refreshToken, ip }) {
    if (typeof refreshToken !== 'string' || refreshToken.length < 20 || refreshToken.length > 200) {
      throw unauthorized('Invalid refresh token');
    }
    const now = Date.now();
    const row = this.db.get('SELECT * FROM refresh_tokens WHERE token_hash = ?', sec.sha256Hex(refreshToken));
    if (!row) throw unauthorized('Invalid refresh token');
    const session = this.db.get('SELECT * FROM auth_sessions WHERE id = ?', row.session_id);
    if (!session || session.revoked_at) throw unauthorized('Session has been revoked');
    if (row.used_at) {
      // A rotated-out token was presented again: assume theft, kill the whole session.
      this.revokeSession(session.user_id, session.id, 'refresh_token_reuse');
      this.audit.record('refresh_reuse_detected', { userId: session.user_id, ip, detail: { sessionId: session.id } });
      throw unauthorized('Refresh token reuse detected; session revoked');
    }
    if (row.expires_at <= now) throw unauthorized('Refresh token expired');
    const user = this.db.get('SELECT * FROM users WHERE id = ?', session.user_id);
    if (!user) throw unauthorized('Invalid refresh token');
    const out = this.db.tx(() => {
      this.db.run('UPDATE refresh_tokens SET used_at = ? WHERE id = ?', now, row.id);
      this.db.run('UPDATE auth_sessions SET last_used_at = ? WHERE id = ?', now, session.id);
      return this._issue(user, session.id, now);
    });
    return out;
  }

  revokeSession(userId, sid, reason = 'user_revoked') {
    const r = this.db.run(
      'UPDATE auth_sessions SET revoked_at = ?, revoke_reason = ? WHERE id = ? AND user_id = ? AND revoked_at IS NULL',
      Date.now(), reason, sid, userId
    );
    if (r.changes) {
      this.audit.record('session_revoked', { userId, detail: { sessionId: sid, reason } });
      this.hooks.onSessionRevoked?.(sid);
    }
    return r.changes > 0;
  }

  revokeOthers(userId, exceptSid, reason = 'user_revoked_others') {
    const rows = this.db.all('SELECT id FROM auth_sessions WHERE user_id = ? AND revoked_at IS NULL AND id != ?', userId, exceptSid ?? '');
    for (const r of rows) this.revokeSession(userId, r.id, reason);
    return rows.length;
  }

  listSessions(userId, currentSid) {
    return this.db
      .all('SELECT * FROM auth_sessions WHERE user_id = ? AND revoked_at IS NULL ORDER BY last_used_at DESC', userId)
      .map((s) => ({
        id: s.id, label: s.label, ip: s.ip, createdAt: iso(s.created_at), lastUsedAt: iso(s.last_used_at), current: s.id === currentSid,
      }));
  }

  async forgotPassword({ email, ip }) {
    const e = typeof email === 'string' ? email.trim().toLowerCase() : '';
    const user = e ? this.db.get('SELECT * FROM users WHERE email = ?', e) : undefined;
    if (!user) return null; // caller always answers 202 so existence is not revealed
    const token = sec.randomToken(32);
    const now = Date.now();
    this.db.tx(() => {
      this.db.run('UPDATE password_resets SET used_at = ? WHERE user_id = ? AND used_at IS NULL', now, user.id);
      this.db.run(
        'INSERT INTO password_resets(id, user_id, token_hash, expires_at, created_at) VALUES (?,?,?,?,?)',
        uuid(), user.id, sec.sha256Hex(token), now + this.cfg.resetTtlSec * 1000, now
      );
    });
    this.audit.record('password_reset_requested', { userId: user.id, ip });
    // Deliberately NOT awaited: awaiting would make the response slower (or a 500) only for real accounts,
    // which reveals which emails are registered. Failures are logged, never surfaced to the caller.
    Promise.resolve()
      .then(() => this.mailer.send({
        to: user.email,
        subject: 'CloudDesk password reset',
        text: `Use this code to reset your CloudDesk password (valid ${Math.round(this.cfg.resetTtlSec / 60)} minutes):\n\n${token}\n\nIf you did not request this, ignore this message.`,
        resetToken: token,
      }))
      .catch((e) => this.log('error', 'password reset mail failed', { err: e.message }));
    return token;
  }

  async resetPassword({ token, newPassword, ip }) {
    if (typeof token !== 'string' || token.length < 20 || token.length > 200) throw bad('invalid_token', 'Reset token is invalid or expired');
    const row = this.db.get('SELECT * FROM password_resets WHERE token_hash = ?', sec.sha256Hex(token));
    const now = Date.now();
    if (!row || row.used_at || row.expires_at <= now) throw bad('invalid_token', 'Reset token is invalid or expired');
    const user = this.db.get('SELECT * FROM users WHERE id = ?', row.user_id);
    checkPassword(newPassword, user.email);
    const hash = await sec.hashPassword(newPassword);
    this.db.tx(() => {
      this.db.run('UPDATE password_resets SET used_at = ? WHERE id = ?', now, row.id);
      this.db.run('UPDATE users SET password_hash = ?, updated_at = ? WHERE id = ?', hash, now, user.id);
    });
    // Everyone is signed out after a reset.
    this.revokeOthers(user.id, null, 'password_reset');
    this.audit.record('password_reset_completed', { userId: user.id, ip });
  }

  async changePassword({ userId, sid, currentPassword, newPassword, ip }) {
    const user = this.db.get('SELECT * FROM users WHERE id = ?', userId);
    if (typeof currentPassword !== 'string' || !(await sec.verifyPassword(currentPassword, user.password_hash))) {
      throw new HttpError(403, 'wrong_password', 'Current password is incorrect');
    }
    checkPassword(newPassword, user.email);
    const hash = await sec.hashPassword(newPassword);
    this.db.run('UPDATE users SET password_hash = ?, updated_at = ? WHERE id = ?', hash, Date.now(), userId);
    const n = this.revokeOthers(userId, sid, 'password_changed');
    this.audit.record('password_changed', { userId, ip, detail: { otherSessionsRevoked: n } });
  }

  getAccount(userId) {
    const u = this.db.get('SELECT * FROM users WHERE id = ?', userId);
    if (!u) throw notFound('Account not found');
    return { ...this.userView(u), settings: JSON.parse(u.settings_json) };
  }

  updateAccount(userId, { displayName, settings }) {
    const u = this.db.get('SELECT * FROM users WHERE id = ?', userId);
    const name = cleanText(displayName, 'displayName', { max: 64, optional: true }) ?? u.display_name;
    let merged = JSON.parse(u.settings_json);
    if (settings !== undefined) {
      if (settings === null || typeof settings !== 'object' || Array.isArray(settings)) throw bad('invalid_settings', 'settings must be an object');
      merged = { ...merged, ...settings };
      if (JSON.stringify(merged).length > 8192) throw bad('invalid_settings', 'settings too large');
    }
    this.db.run('UPDATE users SET display_name = ?, settings_json = ?, updated_at = ? WHERE id = ?', name, JSON.stringify(merged), Date.now(), userId);
    return this.getAccount(userId);
  }
}

module.exports = { AuthService, fileMailer };
