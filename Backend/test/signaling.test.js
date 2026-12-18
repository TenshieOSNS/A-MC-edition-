'use strict';
const { test, describe, before, after } = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const { startApp, api, setupUser, online, establish, connectHost, connectViewer, WsClient, sleep } = require('./harness');

const sha = (s) => crypto.createHash('sha256').update(s).digest('hex');

describe('signaling: session negotiation', () => {
  let app;
  before(async () => { app = await startApp(); });
  after(async () => { await app.stop(); });

  test('full negotiation: request -> host approval -> offer/answer/ICE relay -> update -> end, recorded in history', async () => {
    const u = await setupUser(app, 'flow');
    const { host, viewer } = await online(app, u);
    const { sessionId, accepted, request } = await establish(app, u, { host, viewer }, { permissions: { input: true, clipboard: true, files: false } });
    assert.equal(request.viewer.name, 'flow-phone');
    assert.equal(request.knownDevice, false);
    assert.deepEqual(accepted.permissions, { input: true, clipboard: true, files: false });
    assert.equal(accepted.autoApproved, false);
    assert.ok(Array.isArray(accepted.ice.iceServers));

    viewer.send({ type: 'offer', sessionId, data: { sdp: 'v=0 fake-offer', type: 'offer' } });
    const offer = await host.next('offer');
    assert.deepEqual([offer.from, offer.data.sdp], ['viewer', 'v=0 fake-offer']);
    host.send({ type: 'answer', sessionId, data: { sdp: 'v=0 fake-answer', type: 'answer' } });
    assert.equal((await viewer.next('answer')).data.sdp, 'v=0 fake-answer');
    for (let i = 0; i < 3; i++) {
      viewer.send({ type: 'ice', sessionId, data: { candidate: `candidate:${i}` } });
      assert.equal((await host.next('ice')).data.candidate, `candidate:${i}`);
    }
    host.send({ type: 'ice', sessionId, data: { candidate: 'from-host' } });
    assert.equal((await viewer.next('ice')).from, 'host');

    viewer.send({ type: 'session_update', sessionId, state: 'connected', transport: 'relay' });
    assert.equal((await host.next('session_update')).transport, 'relay');
    viewer.send({ type: 'end_session', sessionId, reason: 'user_disconnect' });
    assert.equal((await host.next('session_ended')).reason, 'user_disconnect');
    await viewer.next('session_ended');

    const hist = (await api(app, 'GET', '/api/history', { token: u.token })).body.sessions;
    assert.equal(hist.length, 1);
    assert.deepEqual([hist[0].status, hist[0].transport, hist[0].endReason, hist[0].hostName, hist[0].viewerName],
      ['ended', 'relay', 'user_disconnect', 'flow-pc', 'flow-phone']);
    assert.equal(typeof hist[0].durationSec, 'number');
    const ev = (await api(app, 'GET', '/api/audit', { token: u.token })).body.events.map((e) => e.event);
    for (const e of ['session_requested', 'session_accepted', 'session_ended']) assert.ok(ev.includes(e), e);
    host.close(); viewer.close();
  });

  test('SDP/ICE are refused until the HOST has accepted', async () => {
    const u = await setupUser(app, 'gate');
    const { host, viewer } = await online(app, u);
    viewer.send({ type: 'connect_request', hostDeviceId: u.host.id });
    const req = await host.next('session_request');
    await viewer.next('session_pending');
    viewer.send({ type: 'offer', sessionId: req.sessionId, data: { sdp: 'x' } });
    assert.equal((await viewer.next('error')).code, 'bad_session_state');
    viewer.send({ type: 'ice', sessionId: req.sessionId, data: { candidate: 'x' } });
    assert.equal((await viewer.next('error')).code, 'bad_session_state');
    await host.expectNone('offer');
    await host.expectNone('ice');
    host.close(); viewer.close();
  });

  test('a viewer cannot accept its own request; roles are enforced for offer/answer', async () => {
    const u = await setupUser(app, 'roles');
    const { host, viewer } = await online(app, u);
    viewer.send({ type: 'connect_request', hostDeviceId: u.host.id });
    const req = await host.next('session_request');
    viewer.send({ type: 'session_accept', sessionId: req.sessionId });
    assert.equal((await viewer.next('error')).code, 'not_allowed');
    host.send({ type: 'session_accept', sessionId: req.sessionId });
    await viewer.next('session_accepted');
    host.send({ type: 'offer', sessionId: req.sessionId, data: { sdp: 'x' } });
    assert.equal((await host.next('error')).code, 'not_allowed');
    viewer.send({ type: 'answer', sessionId: req.sessionId, data: { sdp: 'x' } });
    assert.equal((await viewer.next('error')).code, 'not_allowed');
    host.close(); viewer.close();
  });

  test("a different account cannot see, join or relay into someone else's session", async () => {
    const a = await setupUser(app, 'ownerA');
    const b = await setupUser(app, 'evilB');
    const A = await online(app, a);
    const B = await online(app, b);
    const { sessionId } = await establish(app, a, A);
    B.viewer.send({ type: 'offer', sessionId, data: { sdp: 'evil' } });
    assert.equal((await B.viewer.next('error')).code, 'session_not_found');
    B.host.send({ type: 'end_session', sessionId });
    assert.equal((await B.host.next('error')).code, 'session_not_found');
    B.host.send({ type: 'session_accept', sessionId });
    assert.equal((await B.host.next('error')).code, 'session_not_found');
    await A.host.expectNone('offer');
    for (const c of [...Object.values(A), ...Object.values(B)]) c.close();
  });

  test('connecting to an offline computer fails clearly', async () => {
    const u = await setupUser(app, 'off');
    const viewer = await connectViewer(app, u.token, u.viewer.id);
    await viewer.next('auth_ok'); await viewer.next('presence');
    viewer.send({ type: 'connect_request', hostDeviceId: u.host.id });
    assert.equal((await viewer.next('error')).code, 'host_offline');
    viewer.close();
  });

  test('host denies: viewer is told; pending requests expire if nobody answers', async () => {
    const u = await setupUser(app, 'deny');
    const { host, viewer } = await online(app, u);
    viewer.send({ type: 'connect_request', hostDeviceId: u.host.id });
    const r1 = await host.next('session_request');
    host.send({ type: 'session_deny', sessionId: r1.sessionId, reason: 'busy' });
    const d = await viewer.next('session_denied');
    assert.equal(d.reason, 'busy');
    // second request is ignored by the host -> expires (pendingTimeoutMs = 600 in tests)
    viewer.send({ type: 'connect_request', hostDeviceId: u.host.id });
    const r2 = await host.next('session_request');
    const exp = await viewer.next('session_expired', 3000);
    assert.equal(exp.sessionId, r2.sessionId);
    await host.next('session_expired');
    // an expired session can no longer be accepted
    host.send({ type: 'session_accept', sessionId: r2.sessionId });
    assert.equal((await host.next('error')).code, 'bad_session_state');
    const st = (await api(app, 'GET', '/api/history', { token: u.token })).body.sessions.map((s) => s.status).sort();
    assert.deepEqual(st, ['denied', 'expired']);
    host.close(); viewer.close();
  });

  test('viewer can cancel a pending request', async () => {
    const u = await setupUser(app, 'cancel');
    const { host, viewer } = await online(app, u);
    viewer.send({ type: 'connect_request', hostDeviceId: u.host.id });
    const r = await host.next('session_request');
    viewer.send({ type: 'end_session', sessionId: r.sessionId });
    assert.equal((await host.next('session_ended')).reason, 'cancelled');
    host.send({ type: 'session_accept', sessionId: r.sessionId });
    assert.equal((await host.next('error')).code, 'bad_session_state');
    host.close(); viewer.close();
  });

  test('a new connect_request supersedes the viewer\'s previous live session', async () => {
    const u = await setupUser(app, 'super');
    const { host, viewer } = await online(app, u);
    const first = await establish(app, u, { host, viewer });
    viewer.send({ type: 'connect_request', hostDeviceId: u.host.id });
    assert.equal((await host.next('session_ended')).reason, 'superseded');
    await host.next('session_request');
    const hist = (await api(app, 'GET', '/api/history', { token: u.token })).body.sessions;
    assert.equal(hist.find((s) => s.id === first.sessionId).endReason, 'superseded');
    host.close(); viewer.close();
  });
});

describe('signaling: approval policy & permissions', () => {
  let app;
  before(async () => { app = await startApp(); });
  after(async () => { await app.stop(); });

  test("'auto' acceptance is refused unless the host reported a matching policy AND the viewer was approved before", async () => {
    const u = await setupUser(app, 'auto');
    const { host, viewer } = await online(app, u);
    // 1) default policy (approve every time): auto is rejected
    viewer.send({ type: 'connect_request', hostDeviceId: u.host.id });
    let r = await host.next('session_request');
    host.send({ type: 'session_accept', sessionId: r.sessionId, auto: true });
    assert.equal((await host.next('error')).code, 'auto_not_permitted');
    // 2) host remembers the viewer
    host.send({ type: 'session_accept', sessionId: r.sessionId, remember: true });
    await viewer.next('session_accepted');
    viewer.send({ type: 'end_session', sessionId: r.sessionId });
    await viewer.next('session_ended');
    // 3) still 'always' mode -> auto still rejected even though the device is known
    viewer.send({ type: 'connect_request', hostDeviceId: u.host.id });
    r = await host.next('session_request');
    assert.equal(r.knownDevice, true);
    host.send({ type: 'session_accept', sessionId: r.sessionId, auto: true });
    assert.equal((await host.next('error')).code, 'auto_not_permitted');
    // 4) mode 'unattended' but unattended access switched off -> rejected
    host.send({ type: 'host_status', approvalMode: 'unattended', unattendedEnabled: false });
    await host.next('host_status_ok');
    host.send({ type: 'session_accept', sessionId: r.sessionId, auto: true });
    assert.equal((await host.next('error')).code, 'auto_not_permitted');
    // 5) user explicitly enables unattended access -> allowed, and flagged as automatic
    host.send({ type: 'host_status', approvalMode: 'unattended', unattendedEnabled: true });
    assert.equal((await host.next('host_status_ok')).policy.unattendedEnabled, true);
    assert.equal((await viewer.next('device_policy')).policy.approvalMode, 'unattended');
    host.send({ type: 'session_accept', sessionId: r.sessionId, auto: true });
    assert.equal((await viewer.next('session_accepted')).autoApproved, true);
    const hist = (await api(app, 'GET', '/api/history', { token: u.token })).body.sessions;
    assert.equal(hist.find((s) => s.id === r.sessionId).autoApproved, true);
    host.close(); viewer.close();
  });

  test('unattended policy never auto-accepts a viewer the host has not approved before', async () => {
    const u = await setupUser(app, 'unk');
    const { host, viewer } = await online(app, u);
    host.send({ type: 'host_status', approvalMode: 'unattended', unattendedEnabled: true });
    await host.next('host_status_ok');
    viewer.send({ type: 'connect_request', hostDeviceId: u.host.id });
    const r = await host.next('session_request');
    assert.equal(r.knownDevice, false);
    host.send({ type: 'session_accept', sessionId: r.sessionId, auto: true });
    assert.equal((await host.next('error')).code, 'auto_not_permitted');
    host.close(); viewer.close();
  });

  test('effective permissions can only narrow: requested ∧ host choice ∧ host policy', async () => {
    const u = await setupUser(app, 'perm');
    const { host, viewer } = await online(app, u);
    host.send({ type: 'host_status', fileTransferEnabled: false, clipboardEnabled: true });
    await host.next('host_status_ok');
    // viewer asks for everything; host policy forbids files
    let s = await establish(app, u, { host, viewer }, { permissions: { input: true, clipboard: true, files: true } });
    assert.deepEqual(s.accepted.permissions, { input: true, clipboard: true, files: false });
    viewer.send({ type: 'transfer_start', sessionId: s.sessionId, direction: 'upload', name: 'a.txt', size: 1 });
    assert.equal((await viewer.next('error')).code, 'files_not_permitted');
    viewer.send({ type: 'end_session', sessionId: s.sessionId });
    await viewer.next('session_ended'); await host.next('session_ended');
    // host user narrows further (view-only): the host can't be talked into granting more than requested either
    s = await establish(app, u, { host, viewer }, { permissions: { input: true, clipboard: false, files: false }, accept: { permissions: { input: false, clipboard: true, files: true } } });
    assert.deepEqual(s.accepted.permissions, { input: false, clipboard: false, files: false });
    host.close(); viewer.close();
  });

  test('revoking a remembered device ends its live session immediately and forgets the grant', async () => {
    const u = await setupUser(app, 'revoke');
    const { host, viewer } = await online(app, u);
    const s = await establish(app, u, { host, viewer }, { accept: { remember: true } });
    const grants = (await api(app, 'GET', `/api/devices/${u.host.id}/grants`, { token: u.token })).body.grants;
    assert.equal(grants.length, 1);
    assert.equal(grants[0].viewerName, 'revoke-phone');
    assert.equal((await api(app, 'DELETE', `/api/devices/${u.host.id}/grants/${u.viewer.id}`, { token: u.token })).status, 204);
    assert.equal((await viewer.next('session_ended')).reason, 'access_revoked');
    assert.equal((await host.next('session_ended')).sessionId, s.sessionId);
    assert.equal((await api(app, 'GET', `/api/devices/${u.host.id}/grants`, { token: u.token })).body.grants.length, 0);
    assert.equal((await api(app, 'DELETE', `/api/devices/${u.host.id}/grants/${u.viewer.id}`, { token: u.token })).status, 404);
    host.close(); viewer.close();
  });

  test('invalid host policy values are rejected', async () => {
    const u = await setupUser(app, 'pol');
    const host = await connectHost(app, u.host.token);
    await host.next('auth_ok');
    host.send({ type: 'host_status', approvalMode: 'whenever' });
    assert.equal((await host.next('error')).code, 'invalid_policy');
    host.close();
  });
});

describe('signaling: connection robustness', () => {
  let app;
  // Default access-token TTL on purpose: a 2 s TTL made the resume/removal tests flaky, because
  // whole-second JWT expiry means a token's real lifetime is 1-2 s and it would expire mid-test
  // (the server correctly closes the socket with 4401). Expiry itself is tested below with explicit `exp`.
  before(async () => { app = await startApp(); });
  after(async () => { await app.stop(); });

  test('unauthenticated sockets: must auth within the timeout; other messages are refused', async () => {
    const slow = await new WsClient(app).opened;
    assert.equal((await slow.closed).code, 4408);
    const rude = await new WsClient(app).opened;
    rude.send({ type: 'connect_request', hostDeviceId: 'x' });
    assert.equal((await rude.next('error')).code, 'unauthenticated');
    assert.equal((await rude.closed).code, 4401);
    const wrong = await new WsClient(app).opened;
    wrong.send({ type: 'auth', token: 'nope', deviceId: 'nope' });
    assert.equal((await wrong.closed).code, 4401);
    const wrongDev = await new WsClient(app).opened;
    wrongDev.send({ type: 'auth', deviceToken: 'y'.repeat(43) });
    assert.equal((await wrongDev.closed).code, 4403);
  });

  test('a viewer cannot authenticate with another account\'s device id or a host id', async () => {
    const a = await setupUser(app, 'xa');
    const b = await setupUser(app, 'xb');
    const c1 = await connectViewer(app, a.token, b.viewer.id);
    assert.equal((await c1.closed).code, 4403);
    const c2 = await connectViewer(app, a.token, a.host.id); // host id presented as viewer
    assert.equal((await c2.closed).code, 4403);
  });

  test('access-token expiry closes the viewer socket; auth_refresh with a fresh token extends it', async () => {
    // Tokens with explicit expiries (whole seconds) so the timing is deterministic.
    const u = await setupUser(app, 'ttl');
    const sec = require('../src/security');
    const base = Math.floor(Date.now() / 1000);
    const mk = (exp) => sec.signJwt({ sub: u.reg.user.id, sid: u.reg.sessionId, typ: 'access', iat: base, exp }, app.cfg.jwtSecret);
    const viewer = await connectViewer(app, mk(base + 2), u.viewer.id);
    const ok = await viewer.next('auth_ok');
    assert.equal(ok.tokenExpiresAt, new Date((base + 2) * 1000).toISOString());
    viewer.send({ type: 'auth_refresh', token: mk(base + 4) });
    assert.equal((await viewer.next('auth_refreshed')).tokenExpiresAt, new Date((base + 4) * 1000).toISOString());
    await sleep((base + 2) * 1000 + 400 - Date.now()); // just past the ORIGINAL expiry
    assert.equal(viewer.ws.readyState, 1, 'still connected after the original token would have expired');
    const closed = await Promise.race([viewer.closed, sleep(4000).then(() => null)]);
    assert.equal(closed?.code, 4401, 'closes once the refreshed token expires too');
    assert.ok(Date.now() >= (base + 4) * 1000 - 50, 'closed at the new expiry, not before');
  });

  test('a token that expires without refresh closes the socket', async () => {
    const u = await setupUser(app, 'ttl-plain');
    const sec = require('../src/security');
    const base = Math.floor(Date.now() / 1000);
    const tok = sec.signJwt({ sub: u.reg.user.id, sid: u.reg.sessionId, typ: 'access', iat: base, exp: base + 2 }, app.cfg.jwtSecret);
    const viewer = await connectViewer(app, tok, u.viewer.id);
    await viewer.next('auth_ok');
    assert.equal((await viewer.closed).code, 4401);
    assert.ok(Date.now() >= (base + 2) * 1000 - 50);
  });

  test('auth_refresh with a token from a different login is refused', async () => {
    const u = await setupUser(app, 'ttl2');
    const other = (await api(app, 'POST', '/api/auth/login', { body: { email: u.email, password: 'correct horse battery staple' } })).body;
    const viewer = await connectViewer(app, u.token, u.viewer.id);
    await viewer.next('auth_ok');
    viewer.send({ type: 'auth_refresh', token: other.accessToken });
    assert.equal((await viewer.next('error')).code, 'auth_failed');
    assert.equal((await viewer.closed).code, 4403);
  });

  test('revoking the login session (or logging out) disconnects the viewer socket right away', async () => {
    const u = await setupUser(app, 'rev');
    const viewer = await connectViewer(app, u.token, u.viewer.id);
    await viewer.next('auth_ok');
    await api(app, 'POST', '/api/auth/logout', { token: u.token });
    assert.equal((await viewer.closed).code, 4403);
  });

  test('a second connection for the same host replaces the first (4409) and the host stays online', async () => {
    const u = await setupUser(app, 'dup');
    const viewer = await connectViewer(app, u.token, u.viewer.id);
    await viewer.next('auth_ok'); await viewer.next('presence');
    const h1 = await connectHost(app, u.host.token); await h1.next('auth_ok');
    await viewer.next('device_status');
    const h2 = await connectHost(app, u.host.token); await h2.next('auth_ok');
    assert.equal((await h1.closed).code, 4409);
    await sleep(100);
    assert.equal((await api(app, 'GET', '/api/devices?kind=host', { token: u.token })).body.devices[0].online, true);
    h2.close(); viewer.close();
  });

  test('network drop + resume within the grace window keeps the session; no resume ends it', async () => {
    const u = await setupUser(app, 'resume');
    const tok = (await api(app, 'POST', '/api/auth/login', { body: { email: u.email, password: 'correct horse battery staple' } })).body.accessToken;
    let { host, viewer } = await online(app, { ...u, token: tok });
    const { sessionId } = await establish(app, u, { host, viewer });
    // viewer's network drops (hard close without end_session)
    viewer.ws.close();
    const lost = await host.next('peer_lost');
    assert.deepEqual([lost.sessionId, lost.role], [sessionId, 'viewer']);
    // phone reconnects and resumes
    const tok2 = (await api(app, 'POST', '/api/auth/login', { body: { email: u.email, password: 'correct horse battery staple' } })).body.accessToken;
    viewer = await connectViewer(app, tok2, u.viewer.id);
    await viewer.next('auth_ok'); await viewer.next('presence');
    viewer.send({ type: 'resume_session', sessionId });
    const res = await viewer.next('session_resumed');
    assert.equal(res.peerOnline, true);
    assert.equal((await host.next('peer_resumed')).role, 'viewer');
    // signaling continues (ICE restart offer relays)
    viewer.send({ type: 'offer', sessionId, data: { sdp: 'ice-restart', iceRestart: true } });
    assert.equal((await host.next('offer')).data.iceRestart, true);
    await sleep(700); // longer than the 500ms grace: the timer must have been cancelled
    assert.equal(app.sessions.get(sessionId).status, 'accepted');
    // now the host's network drops and nobody resumes
    host.ws.close();
    await viewer.next('peer_lost');
    const ended = await viewer.next('session_ended', 2000).catch(() => null);
    assert.equal(ended?.reason, 'peer_lost');
    assert.equal(app.sessions.get(sessionId).status, 'ended');
    viewer.close();
  });

  test('removing a device ends its live sessions and tells the other side', async () => {
    const u = await setupUser(app, 'rm');
    const tok = (await api(app, 'POST', '/api/auth/login', { body: { email: u.email, password: 'correct horse battery staple' } })).body.accessToken;
    const { host, viewer } = await online(app, { ...u, token: tok });
    const { sessionId } = await establish(app, u, { host, viewer });
    await api(app, 'DELETE', `/api/devices/${u.host.id}`, { token: tok });
    assert.equal((await viewer.next('session_ended')).reason, 'device_removed');
    assert.equal((await host.closed).code, 4403);
    assert.equal(app.sessions.get(sessionId).status, 'ended');
    viewer.close();
  });

  test('protocol hygiene: bad JSON and unknown types give errors without dropping the socket; binary frames are refused', async () => {
    const u = await setupUser(app, 'hyg');
    const host = await connectHost(app, u.host.token);
    await host.next('auth_ok');
    host.ws.send('{bad json');
    assert.equal((await host.next('error')).code, 'bad_message');
    host.send({ type: 'launch_missiles' });
    assert.equal((await host.next('error')).code, 'unknown_type');
    host.send([1, 2, 3]);
    assert.equal((await host.next('error')).code, 'bad_message');
    host.send({ type: 'ping', t: 7 });
    assert.equal((await host.next('pong')).t, 7);
    host.ws.send(new Uint8Array([1, 2, 3]));
    assert.equal((await host.closed).code, 1003);
  });

  test('message flooding is cut off (4429)', async () => {
    const u = await setupUser(app, 'flood');
    const host = await connectHost(app, u.host.token);
    await host.next('auth_ok');
    for (let i = 0; i < 600; i++) host.ws.send('{"type":"ping"}');
    assert.equal((await host.closed).code, 4429);
  });
});

describe('signaling: file-transfer coordination & integrity', () => {
  let app;
  before(async () => { app = await startApp(); });
  after(async () => { await app.stop(); });

  async function filesSession(label) {
    const u = await setupUser(app, label);
    const peers = await online(app, u);
    const s = await establish(app, u, peers, { permissions: { input: true, clipboard: false, files: true } });
    assert.equal(s.accepted.permissions.files, true);
    return { u, ...peers, ...s };
  }

  test('upload: both sides report the SHA-256 -> completed; history lists it', async () => {
    const { u, host, viewer, sessionId } = await filesSession('xferok');
    const data = 'hello world'.repeat(1000);
    viewer.send({ type: 'transfer_start', sessionId, direction: 'upload', name: 'report.txt', size: data.length });
    const t = await viewer.next('transfer_started');
    await host.next('transfer_started');
    assert.equal(t.direction, 'upload');
    viewer.send({ type: 'transfer_progress', transferId: t.transferId, bytes: 5000 });
    assert.equal((await host.next('transfer_progress')).bytes, 5000);
    viewer.send({ type: 'transfer_report', transferId: t.transferId, sha256: sha(data), bytes: data.length });
    assert.equal((await viewer.next('transfer_update')).status, 'in_progress'); // waiting for the receiver
    host.send({ type: 'transfer_report', transferId: t.transferId, sha256: sha(data), bytes: data.length });
    const done = await host.next((m) => m.type === 'transfer_update' && m.status !== 'in_progress');
    assert.equal(done.status, 'completed');
    const list = (await api(app, 'GET', `/api/transfers?sessionId=${sessionId}`, { token: u.token })).body.transfers;
    assert.deepEqual([list[0].name, list[0].status, list[0].bytesDone], ['report.txt', 'completed', data.length]);
    host.close(); viewer.close();
  });

  test('download direction: host is the sender', async () => {
    const { host, viewer, sessionId } = await filesSession('xferdl');
    viewer.send({ type: 'transfer_start', sessionId, direction: 'download', name: 'photo.png', size: 10 });
    const t = await viewer.next('transfer_started');
    host.send({ type: 'transfer_report', transferId: t.transferId, sha256: sha('abc'), bytes: 10 });
    viewer.send({ type: 'transfer_report', transferId: t.transferId, sha256: sha('abc'), bytes: 10 });
    const done = await viewer.next((m) => m.type === 'transfer_update' && m.status !== 'in_progress');
    assert.equal(done.status, 'completed');
    host.close(); viewer.close();
  });

  test('hash mismatch or wrong size -> failed (integrity_mismatch / size_mismatch)', async () => {
    const { host, viewer, sessionId } = await filesSession('xferbad');
    viewer.send({ type: 'transfer_start', sessionId, direction: 'upload', name: 'a.bin', size: 4 });
    const t = await viewer.next('transfer_started');
    viewer.send({ type: 'transfer_report', transferId: t.transferId, sha256: sha('abcd'), bytes: 4 });
    host.send({ type: 'transfer_report', transferId: t.transferId, sha256: sha('abXd'), bytes: 4 });
    const bad = await host.next((m) => m.type === 'transfer_update' && m.status === 'failed');
    assert.equal(bad.error, 'integrity_mismatch');
    viewer.send({ type: 'transfer_start', sessionId, direction: 'upload', name: 'b.bin', size: 4 });
    const t2 = await viewer.next((m) => m.type === 'transfer_started' && m.name === 'b.bin');
    viewer.send({ type: 'transfer_report', transferId: t2.transferId, sha256: sha('abcd'), bytes: 4 });
    host.send({ type: 'transfer_report', transferId: t2.transferId, sha256: sha('abcd'), bytes: 3 });
    const bad2 = await host.next((m) => m.type === 'transfer_update' && m.transferId === t2.transferId && m.status === 'failed');
    assert.equal(bad2.error, 'size_mismatch');
    host.close(); viewer.close();
  });

  test('cancel, input validation, per-session concurrency cap, and cancellation when the session ends', async () => {
    const { u, host, viewer, sessionId } = await filesSession('xfercx');
    const start = (name, size = 10) => viewer.send({ type: 'transfer_start', sessionId, direction: 'upload', name, size });
    start('c.txt');
    const t = await viewer.next('transfer_started');
    host.send({ type: 'transfer_cancel', transferId: t.transferId });
    assert.equal((await viewer.next((m) => m.type === 'transfer_update' && m.status === 'cancelled')).error, 'cancelled_by_host');
    viewer.send({ type: 'transfer_report', transferId: t.transferId, sha256: 'nothex', bytes: 1 });
    assert.equal((await viewer.next('error')).code, 'bad_message');
    viewer.send({ type: 'transfer_start', sessionId, direction: 'sideways', name: 'x', size: 1 });
    assert.equal((await viewer.next('error')).code, 'bad_message');
    viewer.send({ type: 'transfer_start', sessionId, direction: 'upload', name: 'x', size: -5 });
    assert.equal((await viewer.next('error')).code, 'bad_message');
    viewer.send({ type: 'transfer_start', sessionId, direction: 'upload', name: 'x', size: 1.5 });
    assert.equal((await viewer.next('error')).code, 'bad_message');
    for (let i = 0; i < 4; i++) start(`f${i}`);
    for (let i = 0; i < 4; i++) await viewer.next('transfer_started');
    start('one-too-many');
    assert.equal((await viewer.next('error')).code, 'too_many_transfers');
    viewer.send({ type: 'end_session', sessionId });
    await viewer.next('session_ended');
    const list = (await api(app, 'GET', `/api/transfers?sessionId=${sessionId}`, { token: u.token })).body.transfers;
    assert.ok(list.every((x) => x.status === 'cancelled'), JSON.stringify(list.map((x) => x.status)));
    host.close(); viewer.close();
  });

  test('transfer ids from another account\'s session are not addressable', async () => {
    const A = await filesSession('xferA');
    const B = await filesSession('xferB');
    A.viewer.send({ type: 'transfer_start', sessionId: A.sessionId, direction: 'upload', name: 'secret.txt', size: 1 });
    const t = await A.viewer.next('transfer_started');
    B.viewer.send({ type: 'transfer_cancel', transferId: t.transferId });
    assert.equal((await B.viewer.next('error')).code, 'session_not_found');
    const mine = (await api(app, 'GET', '/api/transfers', { token: B.u.token })).body.transfers;
    assert.equal(mine.length, 0);
    for (const c of [A.host, A.viewer, B.host, B.viewer]) c.close();
  });
});
