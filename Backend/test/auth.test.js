'use strict';
const { test, describe, before, after } = require('node:test');
const assert = require('node:assert/strict');
const { startApp, api, PASSWORD, sleep } = require('./harness');
const sec = require('../src/security');

describe('authentication & accounts', () => {
  let app;
  before(async () => { app = await startApp(); });
  after(async () => { await app.stop(); });

  const register = (email, extra = {}) => api(app, 'POST', '/api/auth/register', { body: { email, password: PASSWORD, ...extra } });

  test('register returns tokens; password is stored as an scrypt hash, never plaintext', async () => {
    const r = await register('Alice@Example.com', { displayName: 'Alice' });
    assert.equal(r.status, 201);
    assert.equal(r.body.user.email, 'alice@example.com'); // normalised
    assert.ok(r.body.accessToken && r.body.refreshToken);
    const row = app.db.get('SELECT password_hash FROM users WHERE email = ?', 'alice@example.com');
    assert.match(row.password_hash, /^scrypt\$32768\$8\$1\$/);
    assert.ok(!row.password_hash.includes(PASSWORD));
    // refresh token only stored hashed
    const stored = app.db.all('SELECT token_hash FROM refresh_tokens');
    assert.ok(stored.every((t) => t.token_hash !== r.body.refreshToken && t.token_hash.length === 64));
  });

  test('duplicate email -> 409; invalid email/weak password -> 400', async () => {
    assert.equal((await register('alice@example.com')).status, 409);
    assert.equal((await register('not-an-email')).body.error.code, 'invalid_email');
    const weak = await api(app, 'POST', '/api/auth/register', { body: { email: 'w@example.com', password: 'short' } });
    assert.equal(weak.body.error.code, 'weak_password');
    const huge = await api(app, 'POST', '/api/auth/register', { body: { email: 'h@example.com', password: 'x'.repeat(300) } });
    assert.equal(huge.status, 400);
  });

  test('login: good, wrong password and unknown email give the same error', async () => {
    const ok = await api(app, 'POST', '/api/auth/login', { body: { email: 'alice@example.com', password: PASSWORD } });
    assert.equal(ok.status, 200);
    const wrong = await api(app, 'POST', '/api/auth/login', { body: { email: 'alice@example.com', password: 'wrong wrong wrong' } });
    const unknown = await api(app, 'POST', '/api/auth/login', { body: { email: 'nobody@example.com', password: 'wrong wrong wrong' } });
    assert.equal(wrong.status, 401);
    assert.deepEqual(wrong.body, unknown.body);
  });

  test('protected endpoints reject missing, garbage, tampered, alg=none and expired tokens', async () => {
    assert.equal((await api(app, 'GET', '/api/account')).status, 401);
    assert.equal((await api(app, 'GET', '/api/account', { token: 'garbage' })).status, 401);
    const r = await register('jwt@example.com');
    const [h, p, s] = r.body.accessToken.split('.');
    const forged = Buffer.from(JSON.stringify({ ...JSON.parse(Buffer.from(p, 'base64url')), sub: 'someone-else' })).toString('base64url');
    assert.equal((await api(app, 'GET', '/api/account', { token: `${h}.${forged}.${s}` })).status, 401);
    const none = `${Buffer.from('{"alg":"none","typ":"JWT"}').toString('base64url')}.${p}.`;
    assert.equal((await api(app, 'GET', '/api/account', { token: none })).status, 401);
    const claims = JSON.parse(Buffer.from(p, 'base64url'));
    const expired = sec.signJwt({ ...claims, exp: Math.floor(Date.now() / 1000) - 5 }, app.cfg.jwtSecret);
    assert.equal((await api(app, 'GET', '/api/account', { token: expired })).status, 401);
    const wrongKey = sec.signJwt(claims, 'x'.repeat(40));
    assert.equal((await api(app, 'GET', '/api/account', { token: wrongKey })).status, 401);
    assert.equal((await api(app, 'GET', '/api/account', { token: r.body.accessToken })).status, 200);
  });

  test('refresh rotates tokens; replaying an old refresh token revokes the whole session', async () => {
    const r = (await register('rot@example.com')).body;
    const r2 = await api(app, 'POST', '/api/auth/refresh', { body: { refreshToken: r.refreshToken } });
    assert.equal(r2.status, 200);
    assert.notEqual(r2.body.refreshToken, r.refreshToken);
    assert.equal((await api(app, 'GET', '/api/account', { token: r2.body.accessToken })).status, 200);
    // attacker replays the original (already-rotated) token
    const replay = await api(app, 'POST', '/api/auth/refresh', { body: { refreshToken: r.refreshToken } });
    assert.equal(replay.status, 401);
    // ...which burns the legitimate chain too
    assert.equal((await api(app, 'POST', '/api/auth/refresh', { body: { refreshToken: r2.body.refreshToken } })).status, 401);
    assert.equal((await api(app, 'GET', '/api/account', { token: r2.body.accessToken })).status, 401);
    const evt = app.audit.list(r.user.id).map((e) => e.event);
    assert.ok(evt.includes('refresh_reuse_detected'));
  });

  test('expired refresh token is rejected', async () => {
    const r = (await register('exp@example.com')).body;
    app.db.run('UPDATE refresh_tokens SET expires_at = ? WHERE token_hash = ?', Date.now() - 1000, sec.sha256Hex(r.refreshToken));
    assert.equal((await api(app, 'POST', '/api/auth/refresh', { body: { refreshToken: r.refreshToken } })).status, 401);
  });

  test('logout revokes the session immediately (access token dies with it)', async () => {
    const r = (await register('out@example.com')).body;
    assert.equal((await api(app, 'POST', '/api/auth/logout', { token: r.accessToken })).status, 204);
    assert.equal((await api(app, 'GET', '/api/account', { token: r.accessToken })).status, 401);
    assert.equal((await api(app, 'POST', '/api/auth/refresh', { body: { refreshToken: r.refreshToken } })).status, 401);
  });

  test('session list and per-session revocation', async () => {
    const a = (await register('sess@example.com')).body;
    const b = (await api(app, 'POST', '/api/auth/login', { body: { email: 'sess@example.com', password: PASSWORD, deviceLabel: 'Pixel 9' } })).body;
    const list = await api(app, 'GET', '/api/auth/sessions', { token: a.accessToken });
    assert.equal(list.body.sessions.length, 2);
    assert.equal(list.body.sessions.filter((s) => s.current).length, 1);
    assert.ok(list.body.sessions.some((s) => s.label === 'Pixel 9'));
    assert.equal((await api(app, 'DELETE', `/api/auth/sessions/${b.sessionId}`, { token: a.accessToken })).status, 204);
    assert.equal((await api(app, 'GET', '/api/account', { token: b.accessToken })).status, 401);
    assert.equal((await api(app, 'GET', '/api/account', { token: a.accessToken })).status, 200);
    assert.equal((await api(app, 'DELETE', `/api/auth/sessions/${b.sessionId}`, { token: a.accessToken })).status, 404);
  });

  test("a user cannot revoke another account's session", async () => {
    const a = (await register('own1@example.com')).body;
    const b = (await register('own2@example.com')).body;
    assert.equal((await api(app, 'DELETE', `/api/auth/sessions/${b.sessionId}`, { token: a.accessToken })).status, 404);
    assert.equal((await api(app, 'GET', '/api/account', { token: b.accessToken })).status, 200);
  });

  test('password reset: mailed token works once, signs out all sessions, old password stops working', async () => {
    const r = (await register('reset@example.com')).body;
    const before = app.mails.length;
    const res = await api(app, 'POST', '/api/auth/password/forgot', { body: { email: 'reset@example.com' } });
    assert.equal(res.status, 202);
    assert.equal(res.body._testToken, undefined, 'token must never be returned by the API');
    const unknown = await api(app, 'POST', '/api/auth/password/forgot', { body: { email: 'ghost@example.com' } });
    assert.deepEqual(unknown.body, res.body); // no account enumeration
    assert.equal(app.mails.length, before + 1);
    const token = app.mails.at(-1).resetToken;
    const newPw = 'a brand new passphrase';
    assert.equal((await api(app, 'POST', '/api/auth/password/reset', { body: { token, newPassword: 'short' } })).status, 400);
    assert.equal((await api(app, 'POST', '/api/auth/password/reset', { body: { token, newPassword: newPw } })).status, 204);
    assert.equal((await api(app, 'POST', '/api/auth/password/reset', { body: { token, newPassword: newPw } })).status, 400); // single use
    assert.equal((await api(app, 'GET', '/api/account', { token: r.accessToken })).status, 401);
    assert.equal((await api(app, 'POST', '/api/auth/login', { body: { email: 'reset@example.com', password: PASSWORD } })).status, 401);
    assert.equal((await api(app, 'POST', '/api/auth/login', { body: { email: 'reset@example.com', password: newPw } })).status, 200);
  });

  test('reset tokens expire and a newer request invalidates the older one', async () => {
    await register('exp2@example.com');
    await api(app, 'POST', '/api/auth/password/forgot', { body: { email: 'exp2@example.com' } });
    const t1 = app.mails.at(-1).resetToken;
    await api(app, 'POST', '/api/auth/password/forgot', { body: { email: 'exp2@example.com' } });
    const t2 = app.mails.at(-1).resetToken;
    assert.equal((await api(app, 'POST', '/api/auth/password/reset', { body: { token: t1, newPassword: 'another long passphrase' } })).status, 400);
    app.db.run('UPDATE password_resets SET expires_at = ?', Date.now() - 1);
    assert.equal((await api(app, 'POST', '/api/auth/password/reset', { body: { token: t2, newPassword: 'another long passphrase' } })).status, 400);
  });

  test('change password requires the current password and signs out other sessions', async () => {
    const a = (await register('chg@example.com')).body;
    const b = (await api(app, 'POST', '/api/auth/login', { body: { email: 'chg@example.com', password: PASSWORD } })).body;
    const bad = await api(app, 'POST', '/api/auth/password/change', { token: a.accessToken, body: { currentPassword: 'nope nope nope', newPassword: 'new long passphrase' } });
    assert.equal(bad.status, 403);
    const ok = await api(app, 'POST', '/api/auth/password/change', { token: a.accessToken, body: { currentPassword: PASSWORD, newPassword: 'new long passphrase' } });
    assert.equal(ok.status, 204);
    assert.equal((await api(app, 'GET', '/api/account', { token: a.accessToken })).status, 200);
    assert.equal((await api(app, 'GET', '/api/account', { token: b.accessToken })).status, 401);
  });

  test('account settings and display name update', async () => {
    const a = (await register('prof@example.com')).body;
    const r = await api(app, 'PATCH', '/api/account', { token: a.accessToken, body: { displayName: 'Prof', settings: { theme: 'dark', fps: 30 } } });
    assert.equal(r.body.displayName, 'Prof');
    assert.deepEqual(r.body.settings, { theme: 'dark', fps: 30 });
    const r2 = await api(app, 'PATCH', '/api/account', { token: a.accessToken, body: { settings: { quality: 'high' } } });
    assert.deepEqual(r2.body.settings, { theme: 'dark', fps: 30, quality: 'high' });
    assert.equal((await api(app, 'PATCH', '/api/account', { token: a.accessToken, body: { settings: [1] } })).status, 400);
  });

  test('audit log records auth events without secrets', async () => {
    const a = (await register('aud@example.com')).body;
    await api(app, 'POST', '/api/auth/login', { body: { email: 'aud@example.com', password: 'wrong wrong wrong' } });
    const ev = await api(app, 'GET', '/api/audit', { token: a.accessToken });
    const names = ev.body.events.map((e) => e.event);
    assert.ok(names.includes('account_registered') && names.includes('login_failed'));
    const raw = JSON.stringify(ev.body);
    assert.ok(!raw.includes(PASSWORD) && !raw.includes(a.refreshToken) && !raw.includes(a.accessToken));
  });

  test('malformed requests: bad JSON, wrong content-type, oversize body, unknown route, wrong method', async () => {
    const base = `http://127.0.0.1:${app.port}`;
    const bad = await fetch(`${base}/api/auth/login`, { method: 'POST', headers: { 'content-type': 'application/json' }, body: '{not json' });
    assert.equal(bad.status, 400);
    const ct = await fetch(`${base}/api/auth/login`, { method: 'POST', headers: { 'content-type': 'text/plain' }, body: 'x' });
    assert.equal(ct.status, 415);
    const big = await fetch(`${base}/api/auth/login`, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ email: 'x'.repeat(100_000) }) });
    assert.equal(big.status, 413);
    assert.equal((await api(app, 'GET', '/api/nope')).status, 404);
    assert.equal((await api(app, 'PUT', '/api/account')).status, 405);
    const sqli = await api(app, 'POST', '/api/auth/login', { body: { email: "' OR 1=1 --", password: PASSWORD } });
    assert.equal(sqli.status, 401);
  });
});

describe('login rate limiting', () => {
  let app;
  before(async () => { app = await startApp({ rate: { loginPerIpEmail: 3, loginPerIp: 1000, authPerIp: 1000, windowMs: 60_000 } }); });
  after(async () => { await app.stop(); });

  test('repeated failures lock out that ip+email with 429 + Retry-After; success resets the counter', async () => {
    await api(app, 'POST', '/api/auth/register', { body: { email: 'rl@example.com', password: PASSWORD } });
    const bad = () => api(app, 'POST', '/api/auth/login', { body: { email: 'rl@example.com', password: 'wrong wrong wrong' } });
    assert.equal((await bad()).status, 401);
    assert.equal((await bad()).status, 401);
    // a success in between resets the failure counter
    assert.equal((await api(app, 'POST', '/api/auth/login', { body: { email: 'rl@example.com', password: PASSWORD } })).status, 200);
    for (let i = 0; i < 3; i++) assert.equal((await bad()).status, 401);
    const locked = await bad();
    assert.equal(locked.status, 429);
    assert.ok(Number(locked.headers.get('retry-after')) >= 1);
    // even the right password is refused while locked
    assert.equal((await api(app, 'POST', '/api/auth/login', { body: { email: 'rl@example.com', password: PASSWORD } })).status, 429);
    // a different account from the same IP is unaffected
    await api(app, 'POST', '/api/auth/register', { body: { email: 'rl2@example.com', password: PASSWORD } });
    assert.equal((await api(app, 'POST', '/api/auth/login', { body: { email: 'rl2@example.com', password: PASSWORD } })).status, 200);
  });
});
