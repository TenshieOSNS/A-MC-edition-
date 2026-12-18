'use strict';
/**
 * Minimal RFC 6455 WebSocket server codec (no dependencies).
 *
 * Scope: text-frame signaling. Enforces masked client frames, reserved-bit
 * checks, control-frame limits, fragmentation reassembly, UTF-8 validation,
 * payload size limits, close handshake. Binary frames are surfaced via the
 * 'binary' event so the owner can reject them.
 */
const crypto = require('node:crypto');
const { EventEmitter } = require('node:events');

const GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';
const OP = { CONT: 0x0, TEXT: 0x1, BIN: 0x2, CLOSE: 0x8, PING: 0x9, PONG: 0xa };
const VALID_CLOSE_CODES = new Set([1000, 1001, 1002, 1003, 1007, 1008, 1009, 1010, 1011]);

function wsErr(code, message) {
  const e = new Error(message);
  e.wsCode = code;
  return e;
}

function acceptKey(key) {
  return crypto.createHash('sha1').update(key + GUID).digest('base64');
}

function encodeFrame(op, payload) {
  const len = payload.length;
  let header;
  if (len < 126) {
    header = Buffer.from([0x80 | op, len]);
  } else if (len < 65536) {
    header = Buffer.alloc(4);
    header[0] = 0x80 | op;
    header[1] = 126;
    header.writeUInt16BE(len, 2);
  } else {
    header = Buffer.alloc(10);
    header[0] = 0x80 | op;
    header[1] = 127;
    header.writeBigUInt64BE(BigInt(len), 2);
  }
  return Buffer.concat([header, payload]);
}

class WsConnection extends EventEmitter {
  constructor(socket, { maxPayload = 256 * 1024, maxBuffered = 1024 * 1024 } = {}) {
    super();
    this.socket = socket;
    this.maxPayload = maxPayload;
    this.maxBuffered = maxBuffered;
    this.buf = Buffer.alloc(0);
    this.fragments = [];
    this.fragLen = 0;
    this.fragOp = null;
    this.closeSent = false;
    this.finished = false;
    this.isAlive = true;
    this._closeTimer = null;
    socket.setNoDelay(true);
    socket.on('data', (d) => this._onData(d));
    socket.on('close', () => this._finish(1006, ''));
    // http.Server sockets are allowHalfOpen: a peer that vanishes with a bare FIN (no close frame)
    // would otherwise leave this socket open forever. Treat it as an abnormal closure.
    socket.on('end', () => {
      this._finish(1006, '');
      socket.destroy();
    });
    socket.on('error', () => {});
  }

  _onData(chunk) {
    if (this.finished) return;
    this.buf = this.buf.length ? Buffer.concat([this.buf, chunk]) : chunk;
    try {
      while (!this.finished && this._parseFrame()) { /* keep parsing */ }
    } catch (e) {
      this.close(e.wsCode || 1002, e.message);
    }
  }

  _parseFrame() {
    const b = this.buf;
    if (b.length < 2) return false;
    const b0 = b[0];
    const b1 = b[1];
    const fin = (b0 & 0x80) !== 0;
    if (b0 & 0x70) throw wsErr(1002, 'reserved bits set');
    const op = b0 & 0x0f;
    if (!(op === 0 || op === 1 || op === 2 || op === 8 || op === 9 || op === 10)) {
      throw wsErr(1002, 'unknown opcode');
    }
    if ((b1 & 0x80) === 0) throw wsErr(1002, 'client frames must be masked');
    let len = b1 & 0x7f;
    let off = 2;
    if (len === 126) {
      if (b.length < 4) return false;
      len = b.readUInt16BE(2);
      off = 4;
    } else if (len === 127) {
      if (b.length < 10) return false;
      const big = b.readBigUInt64BE(2);
      if (big > BigInt(this.maxPayload)) throw wsErr(1009, 'message too big');
      len = Number(big);
      off = 10;
    }
    if (len > this.maxPayload) throw wsErr(1009, 'message too big');
    if (op >= 8 && (!fin || len > 125)) throw wsErr(1002, 'invalid control frame');
    if (b.length < off + 4 + len) return false;
    const mask = b.subarray(off, off + 4);
    const payload = Buffer.allocUnsafe(len);
    for (let i = 0; i < len; i++) payload[i] = b[off + 4 + i] ^ mask[i & 3];
    this.buf = b.subarray(off + 4 + len);
    this._handleFrame(fin, op, payload);
    return true;
  }

  _handleFrame(fin, op, payload) {
    switch (op) {
      case OP.CLOSE: {
        let code = 1005;
        let reason = '';
        if (payload.length === 1) throw wsErr(1002, 'bad close payload');
        if (payload.length >= 2) {
          code = payload.readUInt16BE(0);
          const valid = VALID_CLOSE_CODES.has(code) || (code >= 3000 && code <= 4999);
          if (!valid) throw wsErr(1002, 'bad close code');
          try {
            reason = new TextDecoder('utf-8', { fatal: true }).decode(payload.subarray(2));
          } catch {
            throw wsErr(1007, 'bad close reason');
          }
        }
        if (!this.closeSent) this._sendClose(code === 1005 ? 1000 : code, '');
        this._finish(code, reason);
        this.socket.end();
        return;
      }
      case OP.PING:
        this._write(encodeFrame(OP.PONG, payload));
        return;
      case OP.PONG:
        this.isAlive = true;
        return;
      case OP.CONT:
        if (this.fragOp === null) throw wsErr(1002, 'unexpected continuation');
        break;
      case OP.TEXT:
      case OP.BIN:
        if (this.fragOp !== null) throw wsErr(1002, 'expected continuation');
        this.fragOp = op;
        break;
      default:
        throw wsErr(1002, 'unknown opcode');
    }
    this.fragments.push(payload);
    this.fragLen += payload.length;
    if (this.fragLen > this.maxPayload) throw wsErr(1009, 'message too big');
    if (!fin) return;
    const data = Buffer.concat(this.fragments);
    const kind = this.fragOp;
    this.fragments = [];
    this.fragLen = 0;
    this.fragOp = null;
    if (kind === OP.TEXT) {
      let text;
      try {
        text = new TextDecoder('utf-8', { fatal: true }).decode(data);
      } catch {
        throw wsErr(1007, 'invalid utf-8');
      }
      this.emit('message', text);
    } else {
      this.emit('binary', data);
    }
  }

  _write(buf) {
    if (this.finished || this.socket.destroyed) return false;
    if (this.socket.writableLength > this.maxBuffered) {
      this.terminate();
      return false;
    }
    this.socket.write(buf);
    return true;
  }

  send(text) {
    if (this.closeSent) return false;
    return this._write(encodeFrame(OP.TEXT, Buffer.from(String(text), 'utf8')));
  }

  ping() {
    if (this.closeSent) return;
    this._write(encodeFrame(OP.PING, Buffer.alloc(0)));
  }

  _sendClose(code, reason) {
    if (this.closeSent) return;
    this.closeSent = true;
    const r = Buffer.from(String(reason || ''), 'utf8').subarray(0, 120);
    const payload = Buffer.alloc(2 + r.length);
    payload.writeUInt16BE(code, 0);
    r.copy(payload, 2);
    if (!this.socket.destroyed) this.socket.write(encodeFrame(OP.CLOSE, payload));
  }

  close(code = 1000, reason = '') {
    if (this.finished || this.closeSent) return;
    this._sendClose(code, reason);
    this._closeTimer = setTimeout(() => this.terminate(), 2000);
    this._closeTimer.unref();
    this._closeInfo = { code, reason };
  }

  terminate() {
    if (!this.socket.destroyed) this.socket.destroy();
    this._finish(1006, '');
  }

  _finish(code, reason) {
    if (this.finished) return;
    this.finished = true;
    if (this._closeTimer) clearTimeout(this._closeTimer);
    if (this._closeInfo) ({ code, reason } = this._closeInfo);
    this.emit('close', code, reason);
  }
}

/**
 * Perform the HTTP -> WebSocket upgrade. Returns a WsConnection or null
 * (after writing an HTTP error and destroying the socket).
 */
function handleUpgrade(req, socket, head, { path = '/ws', allowedOrigins = [], maxPayload } = {}) {
  const fail = (status, msg, extra = '') => {
    socket.write(`HTTP/1.1 ${status} ${msg}\r\n${extra}Connection: close\r\nContent-Length: 0\r\n\r\n`);
    socket.destroy();
    return null;
  };
  let pathname;
  try {
    pathname = new URL(req.url, 'http://x').pathname;
  } catch {
    return fail(400, 'Bad Request');
  }
  if (pathname !== path) return fail(404, 'Not Found');
  if (req.method !== 'GET') return fail(405, 'Method Not Allowed');
  const h = req.headers;
  if (String(h.upgrade || '').toLowerCase() !== 'websocket') return fail(400, 'Bad Request');
  if (!String(h.connection || '').toLowerCase().split(',').map((s) => s.trim()).includes('upgrade')) {
    return fail(400, 'Bad Request');
  }
  if (h['sec-websocket-version'] !== '13') return fail(426, 'Upgrade Required', 'Sec-WebSocket-Version: 13\r\n');
  const key = h['sec-websocket-key'];
  if (typeof key !== 'string' || Buffer.from(key, 'base64').length !== 16) return fail(400, 'Bad Request');
  if (h.origin && !allowedOrigins.includes(h.origin)) return fail(403, 'Forbidden');
  socket.write(
    'HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n' +
      `Sec-WebSocket-Accept: ${acceptKey(key)}\r\n\r\n`
  );
  const conn = new WsConnection(socket, { maxPayload });
  if (head && head.length) conn._onData(head);
  return conn;
}

module.exports = { WsConnection, handleUpgrade, encodeFrame, acceptKey, OP };
