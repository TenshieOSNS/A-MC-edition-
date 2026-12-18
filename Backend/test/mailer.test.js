'use strict';
const { test, describe, before, after } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const net = require('node:net');
const tls = require('node:tls');
const { execFileSync } = require('node:child_process');

const { createSmtpMailer } = require('../src/mailer');
const { startApp, api, sleep, PASSWORD } = require('./harness');

let dir; let key; let cert;
before(() => {
  dir = fs.mkdtempSync(path.join(os.tmpdir(), 'cd-smtp-'));
  key = path.join(dir, 'k.pem'); cert = path.join(dir, 'c.pem');
  execFileSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', key, '-out', cert, '-days', '1',
    '-subj', '/CN=localhost', '-addext', 'subjectAltName=DNS:localhost,IP:127.0.0.1'], { stdio: 'ignore' });
});
after(() => fs.rmSync(dir, { recursive: true, force: true }));

/** Scriptable fake SMTP server. Records what it saw. */
function fakeSmtp({ implicitTls = false, starttls = false, user = 'mailer', pass = 's3cret' } = {}) {
  const seen = { commands: [], authOk: null, authWasTls: null, from: null, rcpt: [], raw: null, connections: 0 };
  const tlsOpts = { key: fs.readFileSync(key), cert: fs.readFileSync(cert) };
  const serve = (sock, secure) => {
    let buf = ''; let inData = false;
    const w = (s) => sock.write(s + '\r\n');
    const onData = (d) => {
      buf += d.toString('utf8');
      for (;;) {
        if (inData) {
          const i = buf.indexOf('\r\n.\r\n');
          if (i < 0) return;
          seen.raw = buf.slice(0, i); buf = buf.slice(i + 5); inData = false; w('250 queued'); continue;
        }
        const i = buf.indexOf('\r\n');
        if (i < 0) return;
        const line = buf.slice(0, i); buf = buf.slice(i + 2);
        const verb = line.split(' ')[0].toUpperCase();
        if (verb !== 'AUTH') seen.commands.push(line); else seen.commands.push('AUTH ***');
        if (verb === 'EHLO') {
          w('250-fake.example');
          if (starttls && !secure) w('250-STARTTLS');
          w('250 AUTH PLAIN LOGIN');
        } else if (verb === 'STARTTLS') {
          w('220 ready');
          sock.removeListener('data', onData);
          serve(new tls.TLSSocket(sock, { isServer: true, ...tlsOpts }), true);
          return;
        } else if (verb === 'AUTH') {
          const [, mech, b64] = line.split(' ');
          const [, u, p] = Buffer.from(b64 ?? '', 'base64').toString('utf8').split('\0');
          seen.authWasTls = secure;
          seen.authOk = mech === 'PLAIN' && u === user && p === pass;
          w(seen.authOk ? '235 ok' : '535 bad credentials');
        } else if (verb === 'MAIL') { seen.from = line; w('250 ok'); }
        else if (verb === 'RCPT') { seen.rcpt.push(line); w('250 ok'); }
        else if (verb === 'DATA') { inData = true; w('354 go'); }
        else if (verb === 'QUIT') { w('221 bye'); sock.end(); return; }
        else w('502 no');
      }
    };
    sock.on('data', onData);
    sock.on('error', () => {});
    if (!secure || implicitTls) { /* greeting sent by caller for plain sockets */ }
  };
  const server = implicitTls
    ? tls.createServer(tlsOpts, (s) => { seen.connections++; s.write('220 fake ESMTP\r\n'); serve(s, true); })
    : net.createServer((s) => { seen.connections++; s.write('220 fake ESMTP\r\n'); serve(s, false); });
  return new Promise((res) => server.listen(0, '0.0.0.0', () => res({ server, seen, port: server.address().port, close: () => new Promise((r) => server.close(r)) })));
}

const decodeBody = (raw) => Buffer.from(raw.split('\r\n\r\n')[1].replace(/\r\n/g, ''), 'base64').toString('utf8');
const header = (raw, name) => new RegExp(`^${name}: (.*)$`, 'mi').exec(raw)?.[1];

describe('SMTP mailer', () => {
  test('implicit TLS (465-style) with AUTH PLAIN delivers the message; certificate is verified', async () => {
    const s = await fakeSmtp({ implicitTls: true });
    const m = createSmtpMailer({ host: 'localhost', port: s.port, secure: true, user: 'mailer', pass: 's3cret', from: 'CloudDesk <noreply@example.org>', ca: fs.readFileSync(cert) });
    await m.send({ to: 'bob@example.com', subject: 'Hello', text: 'reset code: abc123\n.leading dot line' });
    assert.equal(s.seen.authOk, true);
    assert.match(s.seen.from, /MAIL FROM:<noreply@example.org>/);
    assert.deepEqual(s.seen.rcpt, ['RCPT TO:<bob@example.com>']);
    assert.equal(header(s.seen.raw, 'Subject'), 'Hello');
    assert.equal(header(s.seen.raw, 'To'), 'bob@example.com');
    assert.equal(decodeBody(s.seen.raw), 'reset code: abc123\n.leading dot line');
    await s.close();
  });

  test('implicit TLS to a server whose cert is not trusted is refused (no silent downgrade of verification)', async () => {
    const s = await fakeSmtp({ implicitTls: true });
    const m = createSmtpMailer({ host: 'localhost', port: s.port, secure: true, user: 'mailer', pass: 's3cret', from: 'a@example.org' }); // no `ca`
    await assert.rejects(m.send({ to: 'bob@example.com', subject: 'x', text: 'x' }), /self.signed|unable to verify|certificate/i);
    assert.equal(s.seen.authOk, null);
    await s.close();
  });

  test('STARTTLS: credentials are sent only AFTER the upgrade', async () => {
    const s = await fakeSmtp({ starttls: true });
    const m = createSmtpMailer({ host: 'localhost', port: s.port, secure: false, user: 'mailer', pass: 's3cret', from: 'a@example.org', ca: fs.readFileSync(cert) });
    await m.send({ to: 'bob@example.com', subject: 'Hi', text: 'body' });
    assert.equal(s.seen.authWasTls, true);
    assert.equal(s.seen.authOk, true);
    assert.equal(s.seen.commands.filter((c) => /^EHLO/i.test(c)).length, 2, 'EHLO is repeated after STARTTLS');
    await s.close();
  });

  test('plain SMTP is allowed to loopback (local relay) but credentials never go to an untrusted plaintext host', async () => {
    const s = await fakeSmtp({});
    await createSmtpMailer({ host: '127.0.0.1', port: s.port, user: 'mailer', pass: 's3cret', from: 'a@example.org' })
      .send({ to: 'bob@example.com', subject: 'Hi', text: 'body' });
    assert.equal(s.seen.authOk, true);
    const s2 = await fakeSmtp({});
    // 127.0.0.2 is reachable but is not in the trusted-loopback list -> treated like a remote host
    await assert.rejects(
      createSmtpMailer({ host: '127.0.0.2', port: s2.port, user: 'mailer', pass: 's3cret', from: 'a@example.org' }).send({ to: 'bob@example.com', subject: 'Hi', text: 'b' }),
      /does not offer STARTTLS/);
    assert.equal(s2.seen.authOk, null, 'no AUTH was attempted');
    assert.equal(s2.seen.from, null, 'no mail was sent');
    // ...unless the operator explicitly opts in
    await createSmtpMailer({ host: '127.0.0.2', port: s2.port, allowInsecure: true, user: 'mailer', pass: 's3cret', from: 'a@example.org' })
      .send({ to: 'bob@example.com', subject: 'Hi', text: 'b' });
    assert.equal(s2.seen.authOk, true);
    await s.close(); await s2.close();
  });

  test('wrong credentials fail with a clear error that does not leak the password', async () => {
    const s = await fakeSmtp({});
    const m = createSmtpMailer({ host: '127.0.0.1', port: s.port, user: 'mailer', pass: 'WRONG-PASSWORD', from: 'a@example.org' });
    await assert.rejects(m.send({ to: 'bob@example.com', subject: 'x', text: 'x' }), (e) => /535/.test(e.message) && !e.message.includes('WRONG-PASSWORD'));
    await s.close();
  });

  test('header injection via recipient, subject or from is rejected before any connection is made', async () => {
    const s = await fakeSmtp({});
    const m = createSmtpMailer({ host: '127.0.0.1', port: s.port, from: 'a@example.org' });
    await assert.rejects(m.send({ to: 'a@b.co\r\nBcc: evil@x.org', subject: 's', text: 't' }), /forbidden|valid address/);
    await assert.rejects(m.send({ to: 'a@b.co', subject: 'hi\r\nBcc: evil@x.org', text: 't' }), /forbidden/);
    await assert.rejects(m.send({ to: 'a@b.co>\r\nRCPT TO:<evil@x.org', subject: 's', text: 't' }), /forbidden|valid address/);
    assert.throws(() => createSmtpMailer({ host: '127.0.0.1', port: s.port, from: 'a@example.org\r\nBcc: x@y.z' }), /forbidden/);
    assert.equal(s.seen.connections, 0);
    await s.close();
  });

  test('non-ASCII subject is RFC 2047 encoded and the UTF-8 body survives', async () => {
    const s = await fakeSmtp({});
    await createSmtpMailer({ host: '127.0.0.1', port: s.port, from: 'a@example.org' }).send({ to: 'bob@example.com', subject: 'Pag-reset ng password ✓', text: 'Kumusta! ñ — 日本語' });
    const subj = header(s.seen.raw, 'Subject');
    assert.match(subj, /^=\?UTF-8\?B\?/);
    assert.equal(Buffer.from(subj.slice(10, -2), 'base64').toString('utf8'), 'Pag-reset ng password ✓');
    assert.equal(decodeBody(s.seen.raw), 'Kumusta! ñ — 日本語');
    await s.close();
  });

  test('a server that never answers times out instead of hanging', async () => {
    const dead = net.createServer(() => { /* accept, say nothing */ });
    await new Promise((r) => dead.listen(0, '127.0.0.1', r));
    const t0 = Date.now();
    await assert.rejects(createSmtpMailer({ host: '127.0.0.1', port: dead.address().port, from: 'a@example.org', timeoutMs: 300 }).send({ to: 'b@c.de', subject: 's', text: 't' }), /timeout/i);
    assert.ok(Date.now() - t0 < 2000);
    await new Promise((r) => { dead.close(r); dead.closeAllConnections?.(); });
  });
});

describe('password reset does not reveal account existence even when mail delivery misbehaves', () => {
  test('a failing mailer still yields the identical 202, and the failure is logged server-side', async () => {
    const logs = [];
    const app = await startApp({ mailer: { send: async () => { throw new Error('smtp down'); } }, logger: (lvl, msg, meta) => logs.push({ lvl, msg, meta }) });
    await api(app, 'POST', '/api/auth/register', { body: { email: 'real@example.com', password: PASSWORD } });
    const real = await api(app, 'POST', '/api/auth/password/forgot', { body: { email: 'real@example.com' } });
    const fake = await api(app, 'POST', '/api/auth/password/forgot', { body: { email: 'nobody@example.com' } });
    assert.equal(real.status, 202);
    assert.deepEqual(real.body, fake.body);
    await sleep(50);
    assert.ok(logs.some((l) => l.lvl === 'error' && /mail failed/.test(l.msg) && l.meta.err === 'smtp down'));
    await app.stop();
  });

  test('a mailer that hangs forever does not slow the response down (no timing oracle)', async () => {
    const app = await startApp({ mailer: { send: () => new Promise(() => {}) } });
    await api(app, 'POST', '/api/auth/register', { body: { email: 'real2@example.com', password: PASSWORD } });
    const t0 = Date.now();
    const r = await api(app, 'POST', '/api/auth/password/forgot', { body: { email: 'real2@example.com' } });
    assert.equal(r.status, 202);
    assert.ok(Date.now() - t0 < 500, `took ${Date.now() - t0}ms`);
    await app.stop();
  });
});
