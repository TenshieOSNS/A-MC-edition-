'use strict';
const crypto = require('node:crypto');
const { promisify } = require('node:util');

const scrypt = promisify(crypto.scrypt);
const SCRYPT = { N: 1 << 15, r: 8, p: 1, keylen: 64, maxmem: 128 * 1024 * 1024 };

const b64u = (buf) => Buffer.from(buf).toString('base64url');
const sha256Hex = (s) => crypto.createHash('sha256').update(s).digest('hex');
const randomToken = (bytes = 32) => crypto.randomBytes(bytes).toString('base64url');

function safeEqual(a, b) {
  const ba = Buffer.from(a);
  const bb = Buffer.from(b);
  return ba.length === bb.length && crypto.timingSafeEqual(ba, bb);
}

/** scrypt$N$r$p$salt$hash — parameters travel with the hash so they can be raised later. */
async function hashPassword(password, params = SCRYPT) {
  const salt = crypto.randomBytes(16);
  const dk = await scrypt(password.normalize('NFKC'), salt, params.keylen, params);
  return ['scrypt', params.N, params.r, params.p, b64u(salt), b64u(dk)].join('$');
}

async function verifyPassword(password, stored) {
  const parts = String(stored).split('$');
  if (parts.length !== 6 || parts[0] !== 'scrypt') return false;
  const [, N, r, p, salt, hash] = parts;
  const expected = Buffer.from(hash, 'base64url');
  const dk = await scrypt(password.normalize('NFKC'), Buffer.from(salt, 'base64url'), expected.length, {
    N: +N, r: +r, p: +p, maxmem: SCRYPT.maxmem,
  });
  return dk.length === expected.length && crypto.timingSafeEqual(dk, expected);
}

// A fixed, valid hash used to spend equal time when the email is unknown (no user enumeration by timing).
let dummyHashPromise;
const dummyHash = () => (dummyHashPromise ??= hashPassword('clouddesk-dummy-password'));

// ---- HS256 JWT (strict: only HS256 accepted, `none` and others rejected) ----
function signJwt(payload, secret) {
  const h = b64u(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
  const p = b64u(JSON.stringify(payload));
  const sig = crypto.createHmac('sha256', secret).update(`${h}.${p}`).digest();
  return `${h}.${p}.${b64u(sig)}`;
}

function verifyJwt(token, secret, nowSec = Math.floor(Date.now() / 1000)) {
  if (typeof token !== 'string') return null;
  const parts = token.split('.');
  if (parts.length !== 3) return null;
  let header;
  let payload;
  try {
    header = JSON.parse(Buffer.from(parts[0], 'base64url').toString('utf8'));
    payload = JSON.parse(Buffer.from(parts[1], 'base64url').toString('utf8'));
  } catch {
    return null;
  }
  if (header.alg !== 'HS256' || header.typ !== 'JWT') return null;
  const expected = crypto.createHmac('sha256', secret).update(`${parts[0]}.${parts[1]}`).digest();
  const given = Buffer.from(parts[2], 'base64url');
  if (given.length !== expected.length || !crypto.timingSafeEqual(given, expected)) return null;
  if (typeof payload.exp !== 'number' || payload.exp <= nowSec) return null;
  return payload;
}

/** coturn `use-auth-secret` ephemeral credentials (TURN REST API draft). */
function turnCredential(secret, userId, ttlSec, nowMs = Date.now()) {
  const username = `${Math.floor(nowMs / 1000) + ttlSec}:${userId}`;
  const credential = crypto.createHmac('sha1', secret).update(username).digest('base64');
  return { username, credential };
}

module.exports = {
  hashPassword, verifyPassword, dummyHash, signJwt, verifyJwt, turnCredential,
  sha256Hex, randomToken, safeEqual,
};
