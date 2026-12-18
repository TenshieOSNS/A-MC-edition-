'use strict';
const http = require('node:http');
const https = require('node:https');
const fs = require('node:fs');

const { loadConfig } = require('./config');
const { openDb } = require('./db');
const { Audit } = require('./audit');
const { AuthService, fileMailer } = require('./auth');
const { createSmtpMailer } = require('./mailer');
const { DeviceService } = require('./devices');
const { SessionService } = require('./sessions');
const { turnCredential } = require('./security');
const { HttpError, bad, unauthorized, notFound, RateLimiter } = require('./util');
const { Hub } = require('../../SignalingServer/src/hub');
const { handleUpgrade } = require('../../SignalingServer/src/ws');

const MAX_BODY = 64 * 1024;

function makeLogger(level = process.env.CLOUDDESK_LOG_LEVEL || 'info') {
  const order = { debug: 0, info: 1, warn: 2, error: 3 };
  return (lvl, msg, meta = {}) => {
    if ((order[lvl] ?? 1) < (order[level] ?? 1)) return;
    process.stdout.write(JSON.stringify({ t: new Date().toISOString(), level: lvl, msg, ...meta }) + '\n');
  };
}

function iceServers(cfg, userId) {
  const servers = [];
  if (cfg.ice.stunUrls.length) servers.push({ urls: cfg.ice.stunUrls });
  const turn = cfg.ice.turnUrls.length > 0 && cfg.ice.turnSecret;
  if (turn) {
    const { username, credential } = turnCredential(cfg.ice.turnSecret, userId, cfg.ice.ttlSec);
    servers.push({ urls: cfg.ice.turnUrls, username, credential });
  }
  return { iceServers: servers, ttlSec: cfg.ice.ttlSec, stunConfigured: cfg.ice.stunUrls.length > 0, turnConfigured: !!turn };
}

function createApp(overrides = {}) {
  const { logger, mailer: mailerOverride, ...cfgOverrides } = overrides;
  const cfg = loadConfig(cfgOverrides);
  const log = logger ?? makeLogger();
  const db = openDb(cfg.dbPath);
  const audit = new Audit(db, log);
  const limiter = new RateLimiter();
  let hub;

  const mailer = mailerOverride ?? (cfg.smtp ? createSmtpMailer(cfg.smtp, log) : fileMailer(cfg.dataDir, log));
  if (!mailerOverride && !cfg.smtp) {
    log('warn', 'No SMTP configured (CLOUDDESK_SMTP_HOST): password-reset codes are written to <data>/outbox.log, not emailed');
  }
  const auth = new AuthService({
    db, cfg, audit, mailer, log,
    hooks: { onSessionRevoked: (sid) => hub?.dropAuthSession(sid) },
  });
  const devices = new DeviceService({
    db, cfg, audit,
    hooks: {
      isOnline: (id) => hub?.isOnline(id) ?? false,
      onDeviceRemoved: (id) => hub?.removeDevice(id, 'device_removed'),
      onDeviceDisabled: (id) => hub?.removeDevice(id, 'device_disabled'),
      onDeviceCredentialRotated: (id) => hub?.rotateCredential(id),
      onGrantRevoked: (h, v) => hub?.revokeGrant(h, v),
    },
  });
  const sessions = new SessionService({ db, audit });
  hub = new Hub({ cfg, auth, devices, sessions, audit, iceFor: (uid) => iceServers(cfg, uid), log });

  // ---------------------------------------------------------------- routing
  const routes = [];
  const route = (method, pattern, opts, handler) => {
    const keys = [];
    const re = new RegExp('^' + pattern.replace(/:([a-zA-Z]+)/g, (_, k) => { keys.push(k); return '([^/]+)'; }) + '/?$');
    routes.push({ method, re, keys, opts, handler });
  };

  const clientIp = (req) => {
    if (cfg.trustProxy) {
      const xff = req.headers['x-forwarded-for'];
      if (typeof xff === 'string' && xff) return xff.split(',')[0].trim();
    }
    return req.socket.remoteAddress ?? '';
  };

  const limit = (key, max, windowMs = cfg.rate.windowMs) => {
    const wait = limiter.take(key, max, windowMs);
    if (wait) throw new HttpError(429, 'rate_limited', 'Too many attempts; try again later', { retryAfter: wait });
  };

  const readJson = (req) => new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', (c) => {
      size += c.length;
      if (size > MAX_BODY * 4) { reject(new HttpError(413, 'too_large', 'Request body too large')); req.destroy(); return; }
      if (size <= MAX_BODY) chunks.push(c); // beyond the limit: drain without buffering so the 413 can be delivered
    });
    req.on('end', () => {
      if (size > MAX_BODY) return reject(new HttpError(413, 'too_large', 'Request body too large'));
      if (!size) return resolve({});
      try {
        const v = JSON.parse(Buffer.concat(chunks).toString('utf8'));
        if (v === null || typeof v !== 'object' || Array.isArray(v)) throw new Error('not an object');
        resolve(v);
      } catch {
        reject(bad('invalid_json', 'Body must be a JSON object'));
      }
    });
    req.on('error', reject);
  });

  const bearer = (req) => {
    const h = req.headers.authorization;
    if (typeof h !== 'string') return null;
    const m = /^(Bearer|Device) (\S+)$/.exec(h);
    return m ? { scheme: m[1], token: m[2] } : null;
  };

  async function handle(req, res) {
    const started = Date.now();
    let status = 500;
    const send = (code, body, headers = {}) => {
      status = code;
      const payload = body === undefined ? '' : JSON.stringify(body);
      res.writeHead(code, {
        'Content-Type': 'application/json; charset=utf-8',
        'Content-Length': Buffer.byteLength(payload),
        'Cache-Control': 'no-store',
        'X-Content-Type-Options': 'nosniff',
        ...(cfg.tls || cfg.trustProxy ? { 'Strict-Transport-Security': 'max-age=31536000' } : {}),
        ...headers,
      });
      res.end(payload);
    };
    try {
      const url = new URL(req.url, 'http://localhost');
      let matched = null;
      let pathMatched = false;
      for (const r of routes) {
        const m = r.re.exec(url.pathname);
        if (!m) continue;
        pathMatched = true;
        if (r.method !== req.method) continue;
        matched = { r, params: Object.fromEntries(r.keys.map((k, i) => [k, decodeURIComponent(m[i + 1])])) };
        break;
      }
      if (!matched) throw pathMatched ? new HttpError(405, 'method_not_allowed', 'Method not allowed') : notFound('No such endpoint');

      const ctx = { req, ip: clientIp(req), params: matched.params, query: Object.fromEntries(url.searchParams), body: {}, auth: null, device: null };
      if (req.method !== 'GET' && req.method !== 'HEAD') {
        const ct = String(req.headers['content-type'] ?? '');
        if (req.headers['content-length'] !== '0' && req.headers['content-length'] !== undefined && !ct.startsWith('application/json')) {
          throw new HttpError(415, 'unsupported_media_type', 'Content-Type must be application/json');
        }
        ctx.body = await readJson(req);
      }
      const mode = matched.r.opts.auth;
      if (mode) {
        const b = bearer(req);
        if (!b) throw unauthorized();
        if (b.scheme === 'Device') {
          if (mode !== 'userOrDevice') throw unauthorized();
          const d = devices.authenticateToken(b.token);
          if (!d) throw unauthorized('Invalid device credential');
          ctx.device = d;
          ctx.userId = d.user_id;
        } else {
          const a = auth.authenticate(b.token);
          ctx.auth = a;
          ctx.userId = a.user.id;
        }
      }
      const out = await matched.r.handler(ctx);
      send(out?.status ?? 200, out?.body, out?.headers);
    } catch (e) {
      if (e instanceof HttpError) {
        send(e.status, { error: { code: e.code, message: e.message } }, e.extra?.retryAfter ? { 'Retry-After': String(e.extra.retryAfter) } : {});
      } else {
        log('error', 'unhandled request error', { err: e?.stack || String(e) });
        send(500, { error: { code: 'internal', message: 'Internal server error' } });
      }
    } finally {
      log('debug', 'http', { method: req.method, path: req.url?.split('?')[0], status, ms: Date.now() - started });
    }
  }

  // ---------------------------------------------------------------- routes
  const ok = (body, status = 200) => ({ status, body });
  const none = () => ({ status: 204 });

  route('GET', '/healthz', {}, () => ok({ ok: true, ...hub.stats() }));

  // -- auth
  route('POST', '/api/auth/register', {}, async (c) => {
    limit(`reg:${c.ip}`, cfg.rate.authPerIp);
    return ok(await auth.register({ ...c.body, label: c.body.deviceLabel, ip: c.ip }), 201);
  });
  route('POST', '/api/auth/login', {}, async (c) => {
    limit(`login-ip:${c.ip}`, cfg.rate.loginPerIp);
    const emailKey = typeof c.body.email === 'string' ? c.body.email.trim().toLowerCase().slice(0, 254) : '';
    const key = `login:${c.ip}:${emailKey}`;
    limit(key, cfg.rate.loginPerIpEmail);
    const out = await auth.login({ ...c.body, label: c.body.deviceLabel, ip: c.ip });
    limiter.reset(key); // only failures accumulate toward the lockout
    return ok(out);
  });
  route('POST', '/api/auth/refresh', {}, (c) => ok(auth.refresh({ refreshToken: c.body.refreshToken, ip: c.ip })));
  route('POST', '/api/auth/logout', { auth: 'user' }, (c) => {
    if (c.body.all === true) auth.revokeOthers(c.userId, c.auth.sid, 'logout_all');
    auth.revokeSession(c.userId, c.auth.sid, 'logout');
    return none();
  });
  route('POST', '/api/auth/password/forgot', {}, async (c) => {
    limit(`forgot:${c.ip}`, cfg.rate.authPerIp);
    const token = await auth.forgotPassword({ email: c.body.email, ip: c.ip });
    // Never reveal whether the account exists. (Token is only exposed by an explicit test-only switch.)
    return ok({ status: 'if_account_exists_email_sent', ...(cfg.exposeResetTokenForTests && token ? { _testToken: token } : {}) }, 202);
  });
  route('POST', '/api/auth/password/reset', {}, async (c) => {
    limit(`reset:${c.ip}`, cfg.rate.authPerIp);
    await auth.resetPassword({ token: c.body.token, newPassword: c.body.newPassword, ip: c.ip });
    return none();
  });
  route('POST', '/api/auth/password/change', { auth: 'user' }, async (c) => {
    await auth.changePassword({ userId: c.userId, sid: c.auth.sid, currentPassword: c.body.currentPassword, newPassword: c.body.newPassword, ip: c.ip });
    return none();
  });
  route('GET', '/api/auth/sessions', { auth: 'user' }, (c) => ok({ sessions: auth.listSessions(c.userId, c.auth.sid) }));
  route('DELETE', '/api/auth/sessions/:id', { auth: 'user' }, (c) => {
    if (!auth.revokeSession(c.userId, c.params.id, 'user_revoked')) throw notFound('Session not found');
    return none();
  });

  // -- account
  route('GET', '/api/account', { auth: 'user' }, (c) => ok(auth.getAccount(c.userId)));
  route('PATCH', '/api/account', { auth: 'user' }, (c) => ok(auth.updateAccount(c.userId, c.body)));

  // -- devices
  route('POST', '/api/devices', { auth: 'user' }, (c) => {
    const r = devices.register(c.userId, c.body, c.ip);
    return ok(r, r.created ? 201 : 200);
  });
  route('GET', '/api/devices', { auth: 'user' }, (c) => {
    if (c.query.kind && c.query.kind !== 'host' && c.query.kind !== 'viewer') throw bad('invalid_kind', "kind must be 'host' or 'viewer'");
    return ok({ devices: devices.list(c.userId, c.query.kind) });
  });
  route('PATCH', '/api/devices/:id', { auth: 'user' }, (c) => ok({ device: devices.update(c.userId, c.params.id, c.body, c.ip) }));
  route('DELETE', '/api/devices/:id', { auth: 'user' }, (c) => { devices.remove(c.userId, c.params.id, c.ip); return none(); });
  route('GET', '/api/devices/:id/grants', { auth: 'user' }, (c) => ok({ grants: devices.listGrants(c.userId, c.params.id) }));
  route('DELETE', '/api/devices/:id/grants/:viewerId', { auth: 'user' }, (c) => {
    devices.revokeGrant(c.userId, c.params.id, c.params.viewerId, c.ip);
    return none();
  });

  // -- history, audit, transfers, ICE
  route('GET', '/api/history', { auth: 'user' }, (c) => ok({ sessions: sessions.history(c.userId, c.query) }));
  route('GET', '/api/audit', { auth: 'user' }, (c) => ok({ events: audit.list(c.userId, c.query.limit) }));
  route('GET', '/api/transfers', { auth: 'user' }, (c) => ok({ transfers: sessions.listTransfers(c.userId, { sessionId: c.query.sessionId, limit: c.query.limit }) }));
  route('GET', '/api/turn-credentials', { auth: 'userOrDevice' }, (c) => ok(iceServers(cfg, c.userId)));

  // ---------------------------------------------------------------- server
  const server = cfg.tls
    ? https.createServer({ cert: fs.readFileSync(cfg.tls.cert), key: fs.readFileSync(cfg.tls.key), minVersion: 'TLSv1.2' }, handle)
    : http.createServer(handle);
  server.requestTimeout = 30_000;
  server.headersTimeout = 15_000;
  server.on('upgrade', (req, socket, head) => {
    const conn = handleUpgrade(req, socket, head, { path: '/ws', allowedOrigins: cfg.allowedOrigins, maxPayload: cfg.ws.maxPayload });
    if (conn) hub.attach(conn, clientIp(req));
  });

  return {
    cfg, db, server, hub, auth, devices, sessions, audit, log,
    listen: (port = cfg.port, host = cfg.host) => new Promise((resolve, reject) => {
      server.once('error', reject);
      server.listen(port, host, () => resolve(server.address()));
    }),
    close: () => new Promise((resolve) => {
      hub.close(); // 1001 close frames to every socket
      const hardStop = setTimeout(() => hub.terminateAll(), 1000); // clients that ignore the handshake
      server.close(() => { clearTimeout(hardStop); try { db.close(); } catch { /* already closed */ } resolve(); });
      server.closeAllConnections?.();
    }),
  };
}

module.exports = { createApp, iceServers };
