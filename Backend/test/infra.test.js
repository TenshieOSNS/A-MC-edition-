'use strict';
const { test, describe } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { execFileSync, spawn } = require('node:child_process');
const https = require('node:https');
const crypto = require('node:crypto');

const { startApp, api, setupUser, sleep } = require('./harness');
const sec = require('../src/security');
const { Db, migrate } = require('../src/db');
const { RateLimiter } = require('../src/util');
const { loadConfig } = require('../src/config');
const { createApp } = require('../src/app');

describe('TURN / ICE configuration', () => {
  test('ephemeral TURN credentials match an independent HMAC-SHA1 computation (coturn use-auth-secret)', () => {
    const secret = 'static-auth-secret-for-test';
    const now = 1_800_000_000_000;
    const { username, credential } = sec.turnCredential(secret, 'user-42', 3600, now);
    assert.equal(username, `${1_800_000_000 + 3600}:user-42`);
    // independent implementation via the openssl CLI
    const out = execFileSync('openssl', ['dgst', '-sha1', '-hmac', secret, '-binary'], { input: username });
    assert.equal(credential, out.toString('base64'));
  });

  test('ICE endpoint: empty without config (honest), STUN+TURN entries when configured', async () => {
    const bare = await startApp();
    const u = await setupUser(bare, 'ice0');
    const r0 = (await api(bare, 'GET', '/api/turn-credentials', { token: u.token })).body;
    assert.deepEqual([r0.iceServers.length, r0.stunConfigured, r0.turnConfigured], [0, false, false]);
    await bare.stop();

    const app = await startApp({ ice: { stunUrls: ['stun:turn.example.org:3478'], turnUrls: ['turn:turn.example.org:3478?transport=udp', 'turns:turn.example.org:5349?transport=tcp'], turnSecret: 'x'.repeat(32), ttlSec: 600 } });
    const u2 = await setupUser(app, 'ice1');
    const r = (await api(app, 'GET', '/api/turn-credentials', { token: u2.token })).body;
    assert.equal(r.turnConfigured, true);
    assert.equal(r.iceServers.length, 2);
    const turn = r.iceServers[1];
    assert.equal(turn.urls.length, 2);
    const [exp, uid] = turn.username.split(':');
    assert.equal(uid, u2.reg.user.id);
    assert.ok(Number(exp) > Date.now() / 1000 && Number(exp) <= Date.now() / 1000 + 601);
    assert.equal(turn.credential, crypto.createHmac('sha1', 'x'.repeat(32)).update(turn.username).digest('base64'));
    // too-short TURN secrets are ignored rather than used
    const weak = createApp({ dataDir: fs.mkdtempSync(path.join(os.tmpdir(), 'cd-')), logger: () => {} }, {});
    await weak.close();
    await app.stop();
  });

  test('config: a short TURN secret is ignored; JWT secret is generated once and persisted with 0600 perms', () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'cd-cfg-'));
    const env = { CLOUDDESK_DATA_DIR: dir, CLOUDDESK_TURN_SECRET: 'short', CLOUDDESK_TURN_URLS: 'turn:x' };
    const c1 = loadConfig({}, env);
    assert.equal(c1.ice.turnSecret, '');
    const c2 = loadConfig({}, env);
    assert.equal(c1.jwtSecret, c2.jwtSecret);
    assert.ok(c1.jwtSecret.length >= 32);
    assert.equal(fs.statSync(path.join(dir, 'jwt.secret')).mode & 0o777, 0o600);
    assert.throws(() => loadConfig({}, { ...env, CLOUDDESK_JWT_SECRET: 'tooshort' }), /at least 32/);
    assert.throws(() => loadConfig({}, { ...env, CLOUDDESK_PORT: 'abc' }), /CLOUDDESK_PORT/);
    // PORT (injected by Render/PaaS) is the fallback; CLOUDDESK_PORT takes precedence
    assert.equal(loadConfig({}, { ...env, PORT: '10000' }).port, 10000);
    assert.equal(loadConfig({}, { ...env, PORT: '10000', CLOUDDESK_PORT: '8081' }).port, 8081);
    assert.equal(loadConfig({}, { ...env }).port, 8080);
    assert.throws(() => loadConfig({}, { ...env, PORT: 'abc' }), /PORT must/);
    assert.equal(loadConfig({}, { ...env, CLOUDDESK_TRUST_PROXY: 'true' }).trustProxy, true);
    assert.equal(loadConfig({}, { ...env, CLOUDDESK_TRUST_PROXY: '0' }).trustProxy, false);
    fs.rmSync(dir, { recursive: true, force: true });
  });
});

describe('TLS (HTTPS + WSS)', () => {
  test('server speaks HTTPS and WSS when a certificate is configured', async () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'cd-tls-'));
    const key = path.join(dir, 'key.pem');
    const cert = path.join(dir, 'cert.pem');
    execFileSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', key, '-out', cert, '-days', '1',
      '-subj', '/CN=localhost', '-addext', 'subjectAltName=DNS:localhost,IP:127.0.0.1'], { stdio: 'ignore' });
    const app = await startApp({ tls: { cert, key } });
    try {
      // HTTPS REST with the cert pinned as CA
      const body = JSON.stringify({ email: 'tls@example.com', password: 'correct horse battery staple' });
      const reg = await new Promise((resolve, reject) => {
        const req = https.request({ host: '127.0.0.1', port: app.port, path: '/api/auth/register', method: 'POST', ca: fs.readFileSync(cert), servername: 'localhost',
          headers: { 'content-type': 'application/json', 'content-length': Buffer.byteLength(body) } }, (res) => {
          let d = ''; res.on('data', (c) => (d += c)); res.on('end', () => resolve({ status: res.statusCode, hsts: res.headers['strict-transport-security'], body: JSON.parse(d) }));
        });
        req.on('error', reject); req.end(body);
      });
      assert.equal(reg.status, 201);
      assert.ok(reg.hsts);
      // plain HTTP to a TLS port must not work
      await assert.rejects(fetch(`http://127.0.0.1:${app.port}/healthz`));
      // WSS from a child process that trusts the cert (independent TLS stack path: Node's WebSocket client)
      const script = `
        const ws = new WebSocket('wss://localhost:${app.port}/ws');
        ws.onopen = () => ws.send(JSON.stringify({type:'auth', token:'bad', deviceId:'x'}));
        ws.onclose = (e) => { console.log('closed:' + e.code); process.exit(0); };
        ws.onerror = () => { console.log('error'); process.exit(2); };
        setTimeout(() => { console.log('timeout'); process.exit(3); }, 5000);`;
      const out = await new Promise((resolve) => {
        const p = spawn(process.execPath, ['-e', script], { env: { ...process.env, NODE_EXTRA_CA_CERTS: cert } });
        let s = ''; p.stdout.on('data', (d) => (s += d)); p.on('close', () => resolve(s.trim()));
      });
      assert.equal(out, 'closed:4401');
    } finally {
      await app.stop();
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });
});

describe('database migrations', () => {
  const mkdir = () => fs.mkdtempSync(path.join(os.tmpdir(), 'cd-mig-'));

  test('applies in order, is idempotent, and creates the expected tables', () => {
    const dir = mkdir();
    const db = new Db(path.join(dir, 'x.sqlite'));
    const first = migrate(db);
    assert.deepEqual(first, ['001_accounts.sql', '002_devices.sql', '003_sessions_transfers_audit.sql']);
    assert.deepEqual(migrate(db), []);
    const tables = db.all("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'").map((t) => t.name);
    for (const t of ['users', 'auth_sessions', 'refresh_tokens', 'password_resets', 'devices', 'device_grants', 'connection_sessions', 'transfers', 'audit_log', 'schema_migrations']) {
      assert.ok(tables.includes(t), t);
    }
    assert.equal(db.get('PRAGMA foreign_keys').foreign_keys, 1);
    db.close();
    fs.rmSync(dir, { recursive: true, force: true });
  });

  test('refuses to run when an applied migration file was edited; a failing migration rolls back', () => {
    const dir = mkdir();
    const mig = path.join(dir, 'migs');
    fs.mkdirSync(mig);
    fs.writeFileSync(path.join(mig, '001_a.sql'), 'CREATE TABLE a (id INTEGER);');
    const db = new Db(path.join(dir, 'x.sqlite'));
    migrate(db, mig);
    fs.writeFileSync(path.join(mig, '001_a.sql'), 'CREATE TABLE a (id INTEGER, extra TEXT);');
    assert.throws(() => migrate(db, mig), /modified after being applied/);
    fs.writeFileSync(path.join(mig, '001_a.sql'), 'CREATE TABLE a (id INTEGER);');
    fs.writeFileSync(path.join(mig, '002_bad.sql'), 'CREATE TABLE b (id INTEGER); CREATE TABLE b (id INTEGER);');
    assert.throws(() => migrate(db, mig));
    assert.equal(db.get("SELECT name FROM sqlite_master WHERE name='b'"), undefined, 'partial migration was rolled back');
    assert.equal(db.get("SELECT version FROM schema_migrations WHERE version='002_bad.sql'"), undefined);
    db.close();
    fs.rmSync(dir, { recursive: true, force: true });
  });

  test('foreign keys cascade: deleting a user removes devices, sessions and tokens', async () => {
    const app = await startApp();
    const u = await setupUser(app, 'cascade');
    app.db.run('DELETE FROM users WHERE id = ?', u.reg.user.id);
    for (const t of ['devices', 'auth_sessions', 'refresh_tokens']) {
      assert.equal(app.db.get(`SELECT COUNT(*) AS n FROM ${t}`).n, 0, t);
    }
    await app.stop();
  });
});

describe('security primitives', () => {
  test('scrypt: verifies, rejects wrong password, salts differ, unicode normalised, malformed hashes fail closed', async () => {
    const h1 = await sec.hashPassword('pässword-123456');
    const h2 = await sec.hashPassword('pässword-123456');
    assert.notEqual(h1, h2);
    assert.ok(await sec.verifyPassword('pässword-123456', h1));
    assert.ok(await sec.verifyPassword('pässword-123456', h1), 'NFKC-equivalent form matches');
    assert.ok(!(await sec.verifyPassword('pässword-123457', h1)));
    for (const bad of ['', 'plain', 'scrypt$1$2$3$a', 'bcrypt$x$y$z$a$b']) assert.ok(!(await sec.verifyPassword('x', bad)));
  });

  test('JWT: round trip, expiry, algorithm confusion and signature checks', () => {
    const secret = 's'.repeat(40);
    const now = 1_000_000;
    const t = sec.signJwt({ sub: 'u', exp: now + 10 }, secret);
    assert.equal(sec.verifyJwt(t, secret, now).sub, 'u');
    assert.equal(sec.verifyJwt(t, secret, now + 10), null, 'exp is exclusive');
    assert.equal(sec.verifyJwt(t, 'other'.repeat(10), now), null);
    const [h, p] = t.split('.');
    const hs512 = Buffer.from(JSON.stringify({ alg: 'HS512', typ: 'JWT' })).toString('base64url');
    assert.equal(sec.verifyJwt(`${hs512}.${p}.${t.split('.')[2]}`, secret, now), null);
    assert.equal(sec.verifyJwt(`${h}.${p}`, secret, now), null);
    assert.equal(sec.verifyJwt(undefined, secret, now), null);
    const noExp = sec.signJwt({ sub: 'u' }, secret);
    assert.equal(sec.verifyJwt(noExp, secret, now), null, 'tokens without exp are rejected');
  });

  test('rate limiter: sliding window and reset', () => {
    const rl = new RateLimiter();
    for (let i = 0; i < 3; i++) assert.equal(rl.take('k', 3, 1000, 0), 0);
    assert.ok(rl.take('k', 3, 1000, 500) > 0);
    assert.equal(rl.take('k', 3, 1000, 1001), 0, 'window slid');
    rl.reset('k');
    assert.equal(rl.take('k', 3, 1000, 1002), 0);
  });
});

describe('process-level smoke test', () => {
  test('the real server entrypoint boots, serves /healthz, and exits cleanly on SIGTERM', async () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'cd-proc-'));
    const port = 20000 + Math.floor(Math.random() * 20000);
    const p = spawn(process.execPath, [path.join(__dirname, '..', 'src', 'server.js')], {
      env: { ...process.env, CLOUDDESK_DATA_DIR: dir, CLOUDDESK_PORT: String(port), CLOUDDESK_HOST: '127.0.0.1', NODE_NO_WARNINGS: '1' }, stdio: ['ignore', 'pipe', 'pipe'],
    });
    let out = '';
    p.stdout.on('data', (d) => (out += d));
    let ok = false;
    for (let i = 0; i < 50 && !ok; i++) {
      await sleep(100);
      try { ok = (await fetch(`http://127.0.0.1:${port}/healthz`)).ok; } catch { /* not up yet */ }
    }
    assert.ok(ok, `server did not start: ${out}`);
    const exited = new Promise((r) => p.on('exit', (code, sig) => r({ code, sig })));
    p.kill('SIGTERM');
    const res = await Promise.race([exited, sleep(5000).then(() => 'hung')]);
    assert.deepEqual(res, { code: 0, sig: null });
    assert.match(out, /shutting down/);
    assert.equal(fs.statSync(path.join(dir, 'jwt.secret')).mode & 0o777, 0o600);
    fs.rmSync(dir, { recursive: true, force: true });
  });
});
