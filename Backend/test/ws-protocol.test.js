'use strict';
/**
 * RFC 6455 conformance checks for the hand-written WebSocket codec, using raw TCP so that
 * malformed traffic (which real client libraries refuse to send) can be exercised.
 * (Well-formed traffic from an independent implementation — Node's built-in WebSocket client —
 * is exercised by every other test file.)
 */
const { test, describe, before, after } = require('node:test');
const assert = require('node:assert/strict');
const net = require('node:net');
const crypto = require('node:crypto');
const { startApp, sleep } = require('./harness');
const { acceptKey } = require('../../SignalingServer/src/ws');

function frame(op, payload = Buffer.alloc(0), { fin = true, mask = true, rsv = 0 } = {}) {
  const p = Buffer.isBuffer(payload) ? payload : Buffer.from(payload);
  const len = p.length;
  const b0 = (fin ? 0x80 : 0) | rsv | op;
  const mb = mask ? 0x80 : 0;
  let h;
  if (len < 126) h = Buffer.from([b0, mb | len]);
  else if (len < 65536) { h = Buffer.alloc(4); h[0] = b0; h[1] = mb | 126; h.writeUInt16BE(len, 2); }
  else { h = Buffer.alloc(10); h[0] = b0; h[1] = mb | 127; h.writeBigUInt64BE(BigInt(len), 2); }
  if (!mask) return Buffer.concat([h, p]);
  const key = crypto.randomBytes(4);
  const m = Buffer.alloc(len);
  for (let i = 0; i < len; i++) m[i] = p[i] ^ key[i % 4];
  return Buffer.concat([h, key, m]);
}

class Raw {
  constructor(port) {
    this.port = port;
    this.buf = Buffer.alloc(0);
    this.head = null;
    this.frames = [];
    this.ended = new Promise((r) => { this._ended = r; });
  }
  async connect(extraHeaders = {}, { path = '/ws', version = '13', key = crypto.randomBytes(16).toString('base64') } = {}) {
    this.key = key;
    this.sock = net.connect(this.port, '127.0.0.1');
    this.sock.on('data', (d) => this._data(d));
    this.sock.on('close', () => this._ended(true));
    this.sock.on('error', () => {});
    await new Promise((r) => this.sock.once('connect', r));
    const lines = [`GET ${path} HTTP/1.1`, 'Host: localhost', 'Upgrade: websocket', 'Connection: Upgrade'];
    if (key) lines.push(`Sec-WebSocket-Key: ${key}`);
    if (version) lines.push(`Sec-WebSocket-Version: ${version}`);
    for (const [k, v] of Object.entries(extraHeaders)) lines.push(`${k}: ${v}`);
    this.sock.write(lines.join('\r\n') + '\r\n\r\n');
    await this.waitHead();
    return this;
  }
  _data(d) {
    this.buf = Buffer.concat([this.buf, d]);
    if (!this.head) {
      const i = this.buf.indexOf('\r\n\r\n');
      if (i < 0) return;
      this.head = this.buf.subarray(0, i).toString();
      this.buf = this.buf.subarray(i + 4);
    }
    for (;;) {
      if (this.buf.length < 2) return;
      let len = this.buf[1] & 0x7f; let off = 2;
      if (len === 126) { if (this.buf.length < 4) return; len = this.buf.readUInt16BE(2); off = 4; }
      else if (len === 127) { if (this.buf.length < 10) return; len = Number(this.buf.readBigUInt64BE(2)); off = 10; }
      if (this.buf.length < off + len) return;
      this.frames.push({ op: this.buf[0] & 0x0f, payload: this.buf.subarray(off, off + len) });
      this.buf = this.buf.subarray(off + len);
    }
  }
  async waitHead() { for (let i = 0; i < 100 && !this.head; i++) await sleep(10); return this.head; }
  async frame(pred, ms = 2000) {
    for (let i = 0; i < ms / 10; i++) {
      const j = this.frames.findIndex(pred);
      if (j >= 0) return this.frames.splice(j, 1)[0];
      await sleep(10);
    }
    throw new Error(`timeout; frames: ${JSON.stringify(this.frames.map((f) => f.op))}`);
  }
  closeCode(f) { return f.payload.length >= 2 ? f.payload.readUInt16BE(0) : 1005; }
  write(b) { this.sock.write(b); }
  destroy() { this.sock.destroy(); }
}

describe('WebSocket codec (RFC 6455)', () => {
  let app;
  before(async () => { app = await startApp({ ws: { maxPayload: 100 * 1024 } }); });
  after(async () => { await app.stop(); });

  test('accept key matches the RFC 6455 §1.3 example', () => {
    assert.equal(acceptKey('dGhlIHNhbXBsZSBub25jZQ=='), 's3pPLMBiTxaQ9kYGzzhZRbK+xOo=');
  });

  test('handshake: 101 with correct Sec-WebSocket-Accept', async () => {
    const c = await new Raw(app.port).connect();
    assert.match(c.head, /^HTTP\/1\.1 101 /);
    assert.ok(c.head.includes(`Sec-WebSocket-Accept: ${acceptKey(c.key)}`));
    c.destroy();
  });

  test('handshake rejections: wrong path 404, bad version 426, missing/short key 400, foreign Origin 403', async () => {
    const status = async (headers, opts) => { const c = await new Raw(app.port).connect(headers, opts); const s = c.head.split(' ')[1]; c.destroy(); return s; };
    assert.equal(await status({}, { path: '/nope' }), '404');
    const c426 = await new Raw(app.port).connect({}, { version: '8' });
    assert.equal(c426.head.split(' ')[1], '426');
    assert.match(c426.head, /Sec-WebSocket-Version: 13/);
    c426.destroy();
    assert.equal(await status({}, { key: '' }), '400');
    assert.equal(await status({}, { key: Buffer.from('short').toString('base64') }), '400');
    assert.equal(await status({ Origin: 'https://evil.example' }), '403');
  });

  test('ping is answered with a pong carrying the same payload', async () => {
    const c = await new Raw(app.port).connect();
    c.write(frame(0x9, 'hello'));
    const f = await c.frame((x) => x.op === 0xa);
    assert.equal(f.payload.toString(), 'hello');
    c.destroy();
  });

  test('fragmented message with an interleaved ping is reassembled', async () => {
    const c = await new Raw(app.port).connect();
    // unauthenticated -> reply is an 'unauthenticated' error, which proves the whole JSON was reassembled
    const json = '{"type":"ping","note":"fragmented"}';
    c.write(frame(0x1, json.slice(0, 10), { fin: false }));
    c.write(frame(0x9, 'p'));
    c.write(frame(0x0, json.slice(10, 20), { fin: false }));
    c.write(frame(0x0, json.slice(20), { fin: true }));
    await c.frame((x) => x.op === 0xa);
    const reply = await c.frame((x) => x.op === 0x1);
    assert.equal(JSON.parse(reply.payload.toString()).code, 'unauthenticated');
    c.destroy();
  });

  test('frames delivered one byte at a time are parsed', async () => {
    const c = await new Raw(app.port).connect();
    const bytes = frame(0x1, '{"type":"ping"}');
    for (const b of bytes) { c.write(Buffer.from([b])); await sleep(1); }
    const reply = await c.frame((x) => x.op === 0x1);
    assert.equal(JSON.parse(reply.payload.toString()).code, 'unauthenticated');
    c.destroy();
  });

  test('64-bit length frames (70 KB, under the 100 KB limit) are accepted', async () => {
    const c = await new Raw(app.port).connect();
    c.write(frame(0x1, JSON.stringify({ type: 'auth', token: 'x', pad: 'a'.repeat(70_000) })));
    const reply = await c.frame((x) => x.op === 0x1);
    assert.equal(JSON.parse(reply.payload.toString()).code, 'auth_failed');
    c.destroy();
  });

  test('protocol violations close with the right codes', async () => {
    const closeCodeFor = async (bytes) => {
      const c = await new Raw(app.port).connect();
      c.write(bytes);
      const f = await c.frame((x) => x.op === 0x8);
      c.destroy();
      return c.closeCode(f);
    };
    assert.equal(await closeCodeFor(frame(0x1, '{}', { mask: false })), 1002, 'unmasked client frame');
    assert.equal(await closeCodeFor(frame(0x1, '{}', { rsv: 0x40 })), 1002, 'reserved bit');
    assert.equal(await closeCodeFor(frame(0x3, '{}')), 1002, 'reserved opcode');
    assert.equal(await closeCodeFor(frame(0x9, 'x', { fin: false })), 1002, 'fragmented control frame');
    assert.equal(await closeCodeFor(frame(0x9, Buffer.alloc(126))), 1002, 'control frame > 125 bytes');
    assert.equal(await closeCodeFor(frame(0x0, 'x')), 1002, 'continuation without start');
    assert.equal(await closeCodeFor(Buffer.concat([frame(0x1, 'a', { fin: false }), frame(0x1, 'b')])), 1002, 'new data frame mid-fragment');
    assert.equal(await closeCodeFor(frame(0x1, Buffer.from([0xff, 0xfe, 0xfd]))), 1007, 'invalid UTF-8');
    assert.equal(await closeCodeFor(frame(0x1, 'a'.repeat(100 * 1024 + 1))), 1009, 'message too big');
    assert.equal(await closeCodeFor(frame(0x8, Buffer.from([0x03, 0xe8, 0xff, 0xfe]))), 1007, 'invalid UTF-8 in close reason');
    assert.equal(await closeCodeFor(frame(0x8, Buffer.from([0x03]))), 1002, 'truncated close payload');
    assert.equal(await closeCodeFor(frame(0x8, Buffer.from([0x03, 0xed]))), 1002, 'illegal close code 1005 on the wire');
  });

  test('oversize 64-bit length header is rejected before buffering (1009)', async () => {
    const c = await new Raw(app.port).connect();
    const h = Buffer.alloc(14);
    h[0] = 0x81; h[1] = 0x80 | 127; h.writeBigUInt64BE(2n ** 40n, 2);
    c.write(h);
    const f = await c.frame((x) => x.op === 0x8);
    assert.equal(c.closeCode(f), 1009);
    c.destroy();
  });

  test('close handshake: server echoes the close code and ends the TCP connection', async () => {
    const c = await new Raw(app.port).connect();
    c.write(frame(0x8, Buffer.from([0x03, 0xe8])));
    const f = await c.frame((x) => x.op === 0x8);
    assert.equal(c.closeCode(f), 1000);
    assert.equal(await Promise.race([c.ended, sleep(1500).then(() => false)]), true);
  });

  test('plain HTTP request to /ws without Upgrade is refused', async () => {
    const res = await fetch(`http://127.0.0.1:${app.port}/ws`);
    assert.equal(res.status, 404); // not a REST route; the upgrade path only answers upgrades
  });
});
