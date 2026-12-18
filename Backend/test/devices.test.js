'use strict';
const { test, describe, before, after } = require('node:test');
const assert = require('node:assert/strict');
const { startApp, api, setupUser, online, connectHost, WsClient, sleep } = require('./harness');

describe('device registry & account synchronization', () => {
  let app;
  before(async () => { app = await startApp({ maxDevicesPerUser: 6 }); });
  after(async () => { await app.stop(); });

  test('a host registered from "Windows" appears in the same account\'s device list as seen from "Android"', async () => {
    const u = await setupUser(app, 'sync');
    // Android logs in separately (a second auth session) and lists computers.
    const android = (await api(app, 'POST', '/api/auth/login', { body: { email: u.email, password: 'correct horse battery staple', deviceLabel: 'Pixel' } })).body;
    const list = await api(app, 'GET', '/api/devices?kind=host', { token: android.accessToken });
    assert.equal(list.body.devices.length, 1);
    assert.equal(list.body.devices[0].id, u.host.id);
    assert.equal(list.body.devices[0].name, 'sync-pc');
    assert.equal(list.body.devices[0].online, false);
    assert.equal(list.body.devices[0].policy.approvalMode, 'always');
    assert.equal(list.body.devices[0].policy.unattendedEnabled, false);
    // the credential is never listed again
    assert.ok(!JSON.stringify(list.body).includes(u.host.token));
    assert.ok(app.db.get('SELECT token_hash FROM devices WHERE id = ?', u.host.id).token_hash !== u.host.token);
  });

  test('online/offline status and last-seen follow the signaling socket', async () => {
    const u = await setupUser(app, 'pres');
    const viewer = await (async () => { const { connectViewer } = require('./harness'); const c = await connectViewer(app, u.token, u.viewer.id); await c.next('auth_ok'); return c; })();
    const p = await viewer.next('presence');
    assert.deepEqual(p.hosts.map((h) => h.online), [false]);
    const host = await connectHost(app, u.host.token);
    await host.next('auth_ok');
    const on = await viewer.next('device_status');
    assert.deepEqual([on.deviceId, on.online], [u.host.id, true]);
    assert.equal((await api(app, 'GET', '/api/devices', { token: u.token })).body.devices.find((d) => d.id === u.host.id).online, true);
    host.close();
    const off = await viewer.next('device_status');
    assert.equal(off.online, false);
    assert.ok(off.lastSeen, 'last-seen timestamp is recorded');
    const d = (await api(app, 'GET', '/api/devices', { token: u.token })).body.devices.find((x) => x.id === u.host.id);
    assert.equal(d.online, false);
    assert.ok(Date.parse(d.lastSeen) > Date.now() - 5000);
    viewer.close();
  });

  test('re-registering the same install is idempotent, keeps the device id, and rotates the credential', async () => {
    const u = await setupUser(app, 'idem');
    const again = await api(app, 'POST', '/api/devices', { token: u.token, body: { kind: 'host', name: 'ignored-new-name', platform: 'windows', installId: `host-install-${app.db.get('SELECT install_id FROM devices WHERE id = ?', u.host.id).install_id.split('-')[2]}-xxxx`, appVersion: '1.2.3' } });
    assert.equal(again.status, 200);
    assert.equal(again.body.created, false);
    assert.equal(again.body.device.id, u.host.id);
    assert.equal(again.body.device.name, 'idem-pc'); // user-chosen name is kept
    assert.equal(again.body.device.appVersion, '1.2.3');
    assert.notEqual(again.body.deviceToken, u.host.token);
    // old credential no longer authenticates; new one does
    const oldSock = await connectHost(app, u.host.token);
    assert.equal((await oldSock.closed).code, 4403);
    const newSock = await connectHost(app, again.body.deviceToken);
    assert.equal((await newSock.next('auth_ok')).deviceId, u.host.id);
    // an online host with a live socket is dropped when its credential rotates
    const again2 = await api(app, 'POST', '/api/devices', { token: u.token, body: { kind: 'host', name: 'x', platform: 'windows', installId: app.db.get('SELECT install_id FROM devices WHERE id = ?', u.host.id).install_id } });
    assert.equal((await newSock.closed).code, 4409);
    assert.ok(again2.body.deviceToken);
  });

  test('rename, disable (blocks connection), re-enable, remove', async () => {
    const u = await setupUser(app, 'life');
    const r = await api(app, 'PATCH', `/api/devices/${u.host.id}`, { token: u.token, body: { name: '  Office PC  ' } });
    assert.equal(r.body.device.name, 'Office PC');
    assert.equal((await api(app, 'PATCH', `/api/devices/${u.host.id}`, { token: u.token, body: { name: '' } })).status, 400);
    assert.equal((await api(app, 'PATCH', `/api/devices/${u.host.id}`, { token: u.token, body: { status: 'bogus' } })).status, 400);

    const host = await connectHost(app, u.host.token);
    await host.next('auth_ok');
    await api(app, 'PATCH', `/api/devices/${u.host.id}`, { token: u.token, body: { status: 'disabled' } });
    assert.equal((await host.closed).code, 4403, 'disabling closes the live socket');
    const blocked = await connectHost(app, u.host.token);
    assert.equal((await blocked.closed).code, 4403);
    await api(app, 'PATCH', `/api/devices/${u.host.id}`, { token: u.token, body: { status: 'authorized' } });
    const back = await connectHost(app, u.host.token);
    await back.next('auth_ok');

    assert.equal((await api(app, 'DELETE', `/api/devices/${u.host.id}`, { token: u.token })).status, 204);
    assert.equal((await back.closed).code, 4403, 'removal closes the live socket');
    assert.equal((await api(app, 'GET', '/api/devices?kind=host', { token: u.token })).body.devices.length, 0);
    const again = await connectHost(app, u.host.token);
    assert.equal((await again.closed).code, 4403, 'removed credential is dead');
    const names = (await api(app, 'GET', '/api/audit', { token: u.token })).body.events.map((e) => e.event);
    for (const e of ['device_registered', 'device_renamed', 'device_disabled', 'device_enabled', 'device_removed']) assert.ok(names.includes(e), e);
  });

  test("accounts are isolated: another user's device ids are indistinguishable from missing ones", async () => {
    const a = await setupUser(app, 'isoA');
    const b = await setupUser(app, 'isoB');
    assert.equal((await api(app, 'PATCH', `/api/devices/${a.host.id}`, { token: b.token, body: { name: 'pwned' } })).status, 404);
    assert.equal((await api(app, 'DELETE', `/api/devices/${a.host.id}`, { token: b.token })).status, 404);
    assert.equal((await api(app, 'GET', `/api/devices/${a.host.id}/grants`, { token: b.token })).status, 404);
    const listB = (await api(app, 'GET', '/api/devices', { token: b.token })).body.devices;
    assert.ok(listB.every((d) => d.id !== a.host.id));
    // B's viewer cannot ask to connect to A's host even if it knows the id
    const { host, viewer } = await online(app, b);
    viewer.send({ type: 'connect_request', hostDeviceId: a.host.id });
    assert.equal((await viewer.next('error')).code, 'host_not_found');
    host.close(); viewer.close();
  });

  test('validation: kind, platform, name, installId; device limit; kind mismatch', async () => {
    const u = await setupUser(app, 'val');
    const post = (body) => api(app, 'POST', '/api/devices', { token: u.token, body });
    const good = { kind: 'viewer', name: 'n', platform: 'android', installId: 'abcdefgh-ijkl' };
    assert.equal((await post({ ...good, kind: 'server' })).body.error.code, 'invalid_kind');
    assert.equal((await post({ ...good, platform: 'plan9' })).body.error.code, 'invalid_platform');
    assert.equal((await post({ ...good, name: undefined })).status, 400);
    assert.equal((await post({ ...good, installId: 'short' })).status, 400);
    assert.equal((await post({ ...good, name: 'a\u0000b\u0007c' })).body.device.name, 'abc'); // control chars stripped
    // same install registered as a different kind -> conflict
    assert.equal((await post({ ...good, kind: 'host' })).body.error.code, 'kind_mismatch');
    // limit is 6 per account (2 already from setupUser + 1 above = 3)
    for (let i = 0; i < 3; i++) assert.equal((await post({ ...good, installId: `limit-install-${i}-aaa` })).status, 201);
    assert.equal((await post({ ...good, installId: 'limit-install-9-aaa' })).body.error.code, 'device_limit');
  });

  test('device credentials: a Device token can fetch ICE config but cannot call user endpoints', async () => {
    const u = await setupUser(app, 'cred');
    assert.equal((await api(app, 'GET', '/api/turn-credentials', { token: u.host.token, scheme: 'Device' })).status, 200);
    assert.equal((await api(app, 'GET', '/api/devices', { token: u.host.token, scheme: 'Device' })).status, 401);
    assert.equal((await api(app, 'GET', '/api/turn-credentials', { token: 'x'.repeat(43), scheme: 'Device' })).status, 401);
  });

  test('connection history survives device removal (names are snapshotted)', async () => {
    const u = await setupUser(app, 'hist');
    const { host, viewer } = await online(app, u);
    viewer.send({ type: 'connect_request', hostDeviceId: u.host.id });
    const req = await host.next('session_request');
    host.send({ type: 'session_deny', sessionId: req.sessionId, reason: 'not now' });
    await viewer.next('session_denied');
    host.close(); viewer.close();
    await api(app, 'DELETE', `/api/devices/${u.host.id}`, { token: u.token });
    const h = (await api(app, 'GET', '/api/history', { token: u.token })).body.sessions;
    assert.equal(h.length, 1);
    assert.equal(h[0].hostName, 'hist-pc');
    assert.equal(h[0].hostDeviceId, null);
    assert.equal(h[0].status, 'denied');
    await sleep(10);
  });
});
