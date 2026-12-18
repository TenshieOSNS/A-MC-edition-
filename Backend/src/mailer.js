'use strict';
/**
 * Minimal SMTP submission client (RFC 5321/4954/3207), zero dependencies.
 * Supports implicit TLS (port 465) and STARTTLS (port 587), AUTH PLAIN / LOGIN.
 * Certificates are always verified (use `ca` for a private CA). Credentials are only sent over TLS,
 * except to a loopback host or when `allowInsecure` is set explicitly by the operator.
 */
const net = require('node:net');
const tls = require('node:tls');
const crypto = require('node:crypto');
const os = require('node:os');

const LOOPBACK = new Set(['localhost', '127.0.0.1', '::1']);

function clean(s, what) {
  if (typeof s !== 'string' || /[\r\n\0]/.test(s)) throw new Error(`${what} contains forbidden characters`);
  return s;
}
function mailbox(s, what) {
  clean(s, what);
  const m = /<([^<>\s]+@[^<>\s]+)>\s*$/.exec(s) || /^([^\s<>@"]+@[^\s<>@"]+)$/.exec(s);
  if (!m) throw new Error(`${what} is not a valid address`);
  return m[1];
}
const encWord = (s) => (/^[\x20-\x7e]*$/.test(s) ? s : `=?UTF-8?B?${Buffer.from(s, 'utf8').toString('base64')}?=`);
const wrap76 = (b64) => b64.replace(/.{1,76}/g, '$&\r\n');

class Conn {
  constructor(sock, timeoutMs) {
    this.timeoutMs = timeoutMs;
    this.buf = '';
    this.cur = [];
    this.replies = [];
    this.waiter = null;
    this.err = null;
    this.attach(sock);
  }
  attach(sock) {
    this.sock = sock;
    sock.on('data', (d) => { this.buf += d.toString('utf8'); this._parse(); });
    sock.on('error', (e) => this._fail(e));
    sock.on('close', () => this._fail(new Error('SMTP connection closed')));
  }
  detach() { this.sock.removeAllListeners('data'); this.sock.removeAllListeners('error'); this.sock.removeAllListeners('close'); }
  _parse() {
    for (;;) {
      const i = this.buf.indexOf('\n');
      if (i < 0) return;
      const line = this.buf.slice(0, i).replace(/\r$/, '');
      this.buf = this.buf.slice(i + 1);
      const m = /^(\d{3})([ -])(.*)$/.exec(line);
      if (!m) { this._fail(new Error('malformed SMTP reply')); return; }
      this.cur.push(m[3]);
      if (m[2] === ' ') {
        this.replies.push({ code: Number(m[1]), lines: this.cur });
        this.cur = [];
        this._wake();
      }
    }
  }
  _fail(e) { this.err ||= e; this._wake(); }
  _wake() {
    const w = this.waiter;
    if (!w) return;
    if (this.replies.length) { this.waiter = null; clearTimeout(w.t); w.resolve(this.replies.shift()); }
    else if (this.err) { this.waiter = null; clearTimeout(w.t); w.reject(this.err); }
  }
  read() {
    return new Promise((resolve, reject) => {
      if (this.replies.length) return resolve(this.replies.shift());
      if (this.err) return reject(this.err);
      const t = setTimeout(() => { this.waiter = null; reject(new Error('SMTP timeout')); this.sock.destroy(); }, this.timeoutMs);
      this.waiter = { resolve, reject, t };
    });
  }
  write(s) { this.sock.write(s); }
  async cmd(line, ok, { secret = false } = {}) {
    this.write(line + '\r\n');
    const r = await this.read();
    if (!ok.includes(r.code)) throw new Error(`SMTP ${secret ? '(auth)' : line.split(' ')[0]} failed: ${r.code} ${r.lines[0] ?? ''}`.trim());
    return r;
  }
}

function createSmtpMailer(opts, log = () => {}) {
  const { host, port = 587, secure = port === 465, user, pass, from, ca, allowInsecure = false, timeoutMs = 15_000 } = opts;
  if (!host || !from) throw new Error('SMTP host and from address are required');
  const fromAddr = mailbox(from, 'from');
  const fromHeader = clean(from, 'from');
  const trusted = secure || LOOPBACK.has(host) || allowInsecure;

  async function send({ to, subject, text }) {
    const rcpt = mailbox(to, 'to');
    clean(subject, 'subject');
    const date = new Date().toUTCString().replace('GMT', '+0000');
    const msgId = `<${crypto.randomUUID()}@${fromAddr.split('@')[1]}>`;
    const message =
      `From: ${fromHeader}\r\nTo: ${rcpt}\r\nSubject: ${encWord(subject)}\r\nDate: ${date}\r\nMessage-ID: ${msgId}\r\n` +
      'MIME-Version: 1.0\r\nContent-Type: text/plain; charset=UTF-8\r\nContent-Transfer-Encoding: base64\r\n\r\n' +
      wrap76(Buffer.from(String(text), 'utf8').toString('base64'));
    const tlsOpts = { host, servername: net.isIP(host) ? undefined : host, ca, rejectUnauthorized: true, minVersion: 'TLSv1.2' };
    const sock = secure ? tls.connect({ ...tlsOpts, port }) : net.connect({ host, port });
    const c = new Conn(sock, timeoutMs);
    try {
      let r = await c.read();
      if (r.code !== 220) throw new Error(`SMTP greeting rejected: ${r.code}`);
      const helo = `EHLO ${os.hostname().replace(/[^A-Za-z0-9.-]/g, '') || 'clouddesk'}`;
      r = await c.cmd(helo, [250]);
      let caps = r.lines.map((l) => l.toUpperCase());
      if (!secure && caps.some((l) => l.startsWith('STARTTLS'))) {
        await c.cmd('STARTTLS', [220]);
        c.detach();
        const upgraded = tls.connect({ ...tlsOpts, socket: sock });
        c.attach(upgraded);
        await new Promise((res, rej) => { upgraded.once('secureConnect', res); upgraded.once('error', rej); });
        c.buf = ''; c.cur = []; c.replies = []; c.err = null;
        r = await c.cmd(helo, [250]);
        caps = r.lines.map((l) => l.toUpperCase());
      } else if (!secure && !trusted) {
        throw new Error('SMTP server does not offer STARTTLS; refusing to continue without TLS (set allowInsecure only for a trusted network)');
      }
      if (user) {
        if (!secure && !c.sock.encrypted && !trusted) throw new Error('refusing to send SMTP credentials without TLS');
        const authLine = caps.find((l) => l.startsWith('AUTH')) ?? '';
        if (authLine.includes('PLAIN')) {
          await c.cmd('AUTH PLAIN ' + Buffer.from(`\0${user}\0${pass ?? ''}`, 'utf8').toString('base64'), [235], { secret: true });
        } else if (authLine.includes('LOGIN')) {
          await c.cmd('AUTH LOGIN', [334], { secret: true });
          await c.cmd(Buffer.from(user).toString('base64'), [334], { secret: true });
          await c.cmd(Buffer.from(pass ?? '').toString('base64'), [235], { secret: true });
        } else {
          throw new Error('SMTP server offers no supported AUTH mechanism (PLAIN, LOGIN)');
        }
      }
      await c.cmd(`MAIL FROM:<${fromAddr}>`, [250]);
      await c.cmd(`RCPT TO:<${rcpt}>`, [250, 251]);
      await c.cmd('DATA', [354]);
      c.write(message.replace(/^\./gm, '..') + '\r\n.\r\n');
      const done = await c.read();
      if (done.code !== 250) throw new Error(`SMTP message rejected: ${done.code} ${done.lines[0] ?? ''}`);
      try { await c.cmd('QUIT', [221]); } catch { /* server may just hang up */ }
      log('info', 'mail sent', { to: rcpt, subject });
    } finally {
      c.sock.destroy();
    }
  }
  return { send };
}

module.exports = { createSmtpMailer };
