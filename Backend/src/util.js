'use strict';
const crypto = require('node:crypto');

class HttpError extends Error {
  constructor(status, code, message, extra) {
    super(message);
    this.status = status;
    this.code = code;
    this.extra = extra;
  }
}
const bad = (code, msg) => new HttpError(400, code, msg);
const unauthorized = (msg = 'Authentication required') => new HttpError(401, 'unauthorized', msg);
const forbidden = (msg = 'Not allowed') => new HttpError(403, 'forbidden', msg);
const notFound = (msg = 'Not found') => new HttpError(404, 'not_found', msg);

const uuid = () => crypto.randomUUID();
const iso = (ms) => (ms == null ? null : new Date(ms).toISOString());

/** Sliding-window rate limiter (in-memory; per process). */
class RateLimiter {
  constructor() { this.hits = new Map(); }
  /** Returns 0 if allowed, else seconds until the oldest hit expires. */
  take(key, max, windowMs, now = Date.now()) {
    if (max <= 0) return 0;
    const arr = (this.hits.get(key) ?? []).filter((t) => now - t < windowMs);
    if (arr.length >= max) {
      this.hits.set(key, arr);
      return Math.max(1, Math.ceil((arr[0] + windowMs - now) / 1000));
    }
    arr.push(now);
    this.hits.set(key, arr);
    if (this.hits.size > 50_000) this.sweep(windowMs, now);
    return 0;
  }
  reset(key) { this.hits.delete(key); }
  sweep(windowMs, now = Date.now()) {
    for (const [k, v] of this.hits) if (!v.some((t) => now - t < windowMs)) this.hits.delete(k);
  }
}

const EMAIL_RE = /^[^\s@]{1,64}@[^\s@]{1,255}\.[^\s@]{2,}$/;
function normEmail(v) {
  if (typeof v !== 'string') throw bad('invalid_email', 'Email is required');
  const e = v.trim().toLowerCase();
  if (e.length > 254 || !EMAIL_RE.test(e)) throw bad('invalid_email', 'Email address is not valid');
  return e;
}
function checkPassword(pw, email) {
  if (typeof pw !== 'string') throw bad('invalid_password', 'Password is required');
  if (pw.length < 10) throw bad('weak_password', 'Password must be at least 10 characters');
  if (pw.length > 256) throw bad('invalid_password', 'Password is too long');
  if (email && pw.toLowerCase() === email) throw bad('weak_password', 'Password must not equal the email address');
}
/** Display strings: trimmed, bounded, no control characters. */
function cleanText(v, field, { min = 1, max = 64, optional = false } = {}) {
  if (v === undefined || v === null) {
    if (optional) return undefined;
    throw bad('invalid_' + field, `${field} is required`);
  }
  if (typeof v !== 'string') throw bad('invalid_' + field, `${field} must be a string`);
  const s = v.replace(/[\u0000-\u001f\u007f]/g, '').trim();
  if (s.length < min || s.length > max) throw bad('invalid_' + field, `${field} must be ${min}-${max} characters`);
  return s;
}

module.exports = {
  HttpError, bad, unauthorized, forbidden, notFound, uuid, iso, RateLimiter,
  normEmail, checkPassword, cleanText,
};
