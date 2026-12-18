'use strict';
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');

function int(env, name, def) {
  const v = env[name];
  if (v === undefined || v === '') return def;
  const n = Number.parseInt(v, 10);
  if (!Number.isFinite(n) || n < 0) throw new Error(`${name} must be a non-negative integer`);
  return n;
}
/** First set variable wins (e.g. CLOUDDESK_PORT, then the PORT that hosts like Render inject). */
function intFrom(env, names, def) {
  for (const name of names) {
    if (env[name] !== undefined && env[name] !== '') return int(env, name, def);
  }
  return def;
}
const truthy = (v) => v === '1' || String(v).toLowerCase() === 'true';
const list = (v) => (v ? v.split(',').map((s) => s.trim()).filter(Boolean) : []);

/** The signing secret is never hardcoded: env var, else generated once and kept (0600) in the data dir. */
function loadOrCreateSecret(file) {
  try {
    const s = fs.readFileSync(file, 'utf8').trim();
    if (s.length >= 32) return s;
  } catch { /* create below */ }
  const s = crypto.randomBytes(48).toString('base64url');
  fs.writeFileSync(file, s + '\n', { mode: 0o600 });
  return s;
}

function loadConfig(overrides = {}, env = process.env) {
  const dataDir = path.resolve(overrides.dataDir ?? env.CLOUDDESK_DATA_DIR ?? './data');
  fs.mkdirSync(dataDir, { recursive: true, mode: 0o700 });
  const jwtSecret = overrides.jwtSecret ?? env.CLOUDDESK_JWT_SECRET ?? loadOrCreateSecret(path.join(dataDir, 'jwt.secret'));
  if (jwtSecret.length < 32) throw new Error('CLOUDDESK_JWT_SECRET must be at least 32 characters');
  const turnSecret = env.CLOUDDESK_TURN_SECRET ?? '';
  const cfg = {
    host: env.CLOUDDESK_HOST ?? '0.0.0.0',
    // CLOUDDESK_PORT wins; PORT is the fallback injected by Render/most PaaS hosts.
    port: intFrom(env, ['CLOUDDESK_PORT', 'PORT'], 8080),
    dataDir,
    dbPath: path.join(dataDir, 'clouddesk.sqlite'),
    jwtSecret,
    accessTtlSec: int(env, 'CLOUDDESK_ACCESS_TTL_SEC', 15 * 60),
    refreshTtlSec: int(env, 'CLOUDDESK_REFRESH_TTL_SEC', 30 * 24 * 3600),
    resetTtlSec: int(env, 'CLOUDDESK_RESET_TTL_SEC', 3600),
    trustProxy: truthy(env.CLOUDDESK_TRUST_PROXY),
    tls: env.CLOUDDESK_TLS_CERT && env.CLOUDDESK_TLS_KEY
      ? { cert: env.CLOUDDESK_TLS_CERT, key: env.CLOUDDESK_TLS_KEY } : null,
    allowedOrigins: list(env.CLOUDDESK_ALLOWED_ORIGINS),
    maxDevicesPerUser: int(env, 'CLOUDDESK_MAX_DEVICES', 50),
    rate: {
      loginPerIpEmail: int(env, 'CLOUDDESK_RATE_LOGIN_PER_IP_EMAIL', 5),
      loginPerIp: int(env, 'CLOUDDESK_RATE_LOGIN_PER_IP', 40),
      authPerIp: int(env, 'CLOUDDESK_RATE_AUTH_PER_IP', 20),
      windowMs: int(env, 'CLOUDDESK_RATE_WINDOW_MS', 15 * 60 * 1000),
    },
    ws: {
      authTimeoutMs: int(env, 'CLOUDDESK_WS_AUTH_TIMEOUT_MS', 10_000),
      pingIntervalMs: int(env, 'CLOUDDESK_WS_PING_MS', 20_000),
      pendingTimeoutMs: int(env, 'CLOUDDESK_SESSION_PENDING_MS', 60_000),
      resumeGraceMs: int(env, 'CLOUDDESK_SESSION_RESUME_GRACE_MS', 20_000),
      maxPayload: 256 * 1024,
    },
    ice: {
      stunUrls: list(env.CLOUDDESK_STUN_URLS),
      turnUrls: list(env.CLOUDDESK_TURN_URLS),
      turnSecret: turnSecret.length >= 16 ? turnSecret : '',
      ttlSec: int(env, 'CLOUDDESK_TURN_TTL_SEC', 3600),
    },
    smtp: env.CLOUDDESK_SMTP_HOST ? {
      host: env.CLOUDDESK_SMTP_HOST,
      port: int(env, 'CLOUDDESK_SMTP_PORT', 587),
      secure: env.CLOUDDESK_SMTP_SECURE === '1' ? true : undefined, // default: implicit TLS only on port 465
      user: env.CLOUDDESK_SMTP_USER || undefined,
      pass: env.CLOUDDESK_SMTP_PASS_FILE ? fs.readFileSync(env.CLOUDDESK_SMTP_PASS_FILE, 'utf8').trim() : (env.CLOUDDESK_SMTP_PASS || undefined),
      from: env.CLOUDDESK_SMTP_FROM || '',
      ca: env.CLOUDDESK_SMTP_CA_FILE ? fs.readFileSync(env.CLOUDDESK_SMTP_CA_FILE) : undefined,
      allowInsecure: env.CLOUDDESK_SMTP_ALLOW_INSECURE === '1',
    } : null,
    exposeResetTokenForTests: false,
  };
  return deepMerge(cfg, overrides);
}

function deepMerge(base, extra) {
  for (const [k, v] of Object.entries(extra)) {
    if (v && typeof v === 'object' && !Array.isArray(v) && base[k] && typeof base[k] === 'object') {
      deepMerge(base[k], v);
    } else {
      base[k] = v;
    }
  }
  return base;
}

module.exports = { loadConfig };
