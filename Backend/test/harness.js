'use strict';
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { createApp } = require('../src/app');

const PASSWORD = 'correct horse battery staple';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function startApp(overrides = {}) {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'clouddesk-test-'));
  const mails = [];
  const app = createApp({
    dataDir,
    logger: () => {},
    mailer: { async send(m) { mails.push(m); } },
    ws: { authTimeoutMs: 400, pingIntervalMs: 60_000, pendingTimeoutMs: 600, resumeGraceMs: 500 },
    rate: { loginPerIpEmail: 100, loginPerIp: 1000, authPerIp: 1000 },
    ...overrides,
  });
  const addr = await app.listen(0, '127.0.0.1');
  app.port = addr.port;
  app.mails = mails;
  app.stop = async () => { await app.close(); fs.rmSync(dataDir, { recursive: true, force: true }); };
  return app;
}

async function api(app, method, p, { body, token, scheme = 'Bearer', headers } = {}) {
  const res = await fetch(`http://127.0.0.1:${app.port}${p}`, {
    method,
    headers: { ...(body !== undefined ? { 'content-type': 'application/json' } : {}), ...(token ? { authorization: `${scheme} ${token}` } : {}), ...headers },
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  let json;
  try { json = JSON.parse(text); } catch { /* empty body */ }
  return { status: res.status, body: json, headers: res.headers };
}

class WsClient {
  constructor(app) {
    this.ws = new WebSocket(`ws://127.0.0.1:${app.port}/ws`);
    this.queue = [];
    this.waiters = [];
    this.closeInfo = null;
    this.closed = new Promise((res) => { this._res = res; });
    this.opened = new Promise((res, rej) => {
      this.ws.addEventListener('open', () => res(this));
      this.ws.addEventListener('error', () => rej(new Error('websocket error')));
    });
    this.ws.addEventListener('message', (ev) => this._push(JSON.parse(ev.data)));
    this.ws.addEventListener('close', (ev) => {
      this.closeInfo = { code: ev.code, reason: ev.reason };
      this._res(this.closeInfo);
    });
  }
  _push(m) {
    const i = this.waiters.findIndex((w) => w.match(m));
    if (i >= 0) { const [w] = this.waiters.splice(i, 1); clearTimeout(w.timer); w.resolve(m); } else this.queue.push(m);
  }
  send(obj) { this.ws.send(JSON.stringify(obj)); }
  /** Resolve with the next message of `type` (or matching predicate); other messages stay queued. */
  next(type, timeoutMs = 2500) {
    const match = typeof type === 'function' ? type : (m) => m.type === type;
    const i = this.queue.findIndex(match);
    if (i >= 0) return Promise.resolve(this.queue.splice(i, 1)[0]);
    return new Promise((resolve, reject) => {
      const w = { match, resolve };
      w.timer = setTimeout(() => {
        this.waiters = this.waiters.filter((x) => x !== w);
        reject(new Error(`timeout waiting for ${typeof type === 'string' ? type : 'message'}; queued: ${JSON.stringify(this.queue.map((q) => q.type))}`));
      }, timeoutMs);
      this.waiters.push(w);
    });
  }
  /** Assert nothing matching arrives within `ms`. */
  async expectNone(type, ms = 250) {
    await sleep(ms);
    if (this.queue.some((m) => m.type === type)) throw new Error(`unexpected ${type} message`);
  }
  close() { try { this.ws.close(); } catch { /* ignore */ } }
}

async function connectHost(app, deviceToken) {
  const c = await new WsClient(app).opened;
  c.send({ type: 'auth', deviceToken });
  return c;
}
async function connectViewer(app, accessToken, deviceId) {
  const c = await new WsClient(app).opened;
  c.send({ type: 'auth', token: accessToken, deviceId });
  return c;
}

let counter = 0;
/** Register a user with one Windows host and one Android viewer device. */
async function setupUser(app, label = 'user') {
  const email = `${label}${++counter}@example.com`;
  const reg = await api(app, 'POST', '/api/auth/register', { body: { email, password: PASSWORD, displayName: label } });
  if (reg.status !== 201) throw new Error(`register failed: ${JSON.stringify(reg.body)}`);
  const token = reg.body.accessToken;
  const h = await api(app, 'POST', '/api/devices', { token, body: { kind: 'host', name: `${label}-pc`, platform: 'windows', installId: `host-install-${counter}-xxxx` } });
  const v = await api(app, 'POST', '/api/devices', { token, body: { kind: 'viewer', name: `${label}-phone`, platform: 'android', installId: `viewer-install-${counter}-xxx` } });
  return { email, reg: reg.body, token, host: { ...h.body.device, token: h.body.deviceToken }, viewer: { ...v.body.device, token: v.body.deviceToken } };
}

/** Bring up host + viewer sockets for a user and wait until both are authenticated. */
async function online(app, u) {
  const host = await connectHost(app, u.host.token);
  await host.next('auth_ok');
  const viewer = await connectViewer(app, u.token, u.viewer.id);
  await viewer.next('auth_ok');
  await viewer.next('presence');
  return { host, viewer };
}

/** Run the happy-path negotiation up to `session_accepted`; returns the session id. */
async function establish(app, u, { host, viewer }, { permissions, accept = {} } = {}) {
  viewer.send({ type: 'connect_request', hostDeviceId: u.host.id, permissions });
  const req = await host.next('session_request');
  await viewer.next('session_pending');
  host.send({ type: 'session_accept', sessionId: req.sessionId, ...accept });
  const acc = await viewer.next('session_accepted');
  await host.next('session_accepted');
  return { sessionId: req.sessionId, accepted: acc, request: req };
}

module.exports = { startApp, api, WsClient, connectHost, connectViewer, setupUser, online, establish, sleep, PASSWORD };
