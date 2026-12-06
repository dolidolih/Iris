// 검증에 쓰는 아주 작은 HTTP·WebSocket 클라이언트 (의존성 없음).
//
// Node 의 fetch / WebSocket 을 쓰지 않는 이유: 자체 서명 인증서의 지문을 직접 확인해야 하고,
// WebSocket 에 헤더를 붙여야 하고, 프레임이 도착한 시각을 정확히 알아야 하기 때문입니다.
import http from 'node:http';
import https from 'node:https';
import net from 'node:net';
import tls from 'node:tls';
import { createHash, randomBytes } from 'node:crypto';

/**
 * @returns {Promise<{ status: number, headers: Record<string, string|string[]>, body: string, json: any, fingerprint: string|null }>}
 */
export function request(url, { method = 'GET', headers = {}, body, timeout = 10_000, pin } = {}) {
  const u = new URL(url);
  const lib = u.protocol === 'https:' ? https : http;
  const payload = body === undefined ? undefined : typeof body === 'string' ? body : JSON.stringify(body);
  return new Promise((resolve, reject) => {
    const req = lib.request(
      u,
      {
        method,
        timeout,
        agent: false,
        // 자체 서명 인증서라 CA 검증은 할 수 없습니다. 대신 지문을 돌려주어 호출자가 확인하고,
        // 호출자가 기대하는 지문(pin)을 주면 다를 때 응답을 버립니다.
        rejectUnauthorized: false,
        headers: {
          ...(payload === undefined ? {} : { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) }),
          ...headers,
        },
      },
      (res) => {
        const presented = res.socket.getPeerCertificate?.()?.fingerprint256 ?? null;
        if (pin && presented !== pin) {
          res.destroy();
          return reject(new Error(`certificate fingerprint mismatch: expected ${pin}, got ${presented}`));
        }
        const chunks = [];
        res.on('data', (c) => chunks.push(c));
        res.on('end', () => {
          const text = Buffer.concat(chunks).toString('utf8');
          let json = null;
          try { json = JSON.parse(text); } catch { /* JSON 이 아닌 응답 */ }
          resolve({
            status: res.statusCode,
            headers: res.headers,
            body: text,
            json,
            fingerprint: presented,
          });
        });
      }
    );
    req.on('timeout', () => req.destroy(new Error('timeout')));
    req.on('error', reject);
    req.end(payload);
  });
}

/**
 * WebSocket 에 연결합니다 (ws:// 또는 wss://). 텍스트 프레임이 올 때마다 onMessage(text, 도착 시각 ns).
 * 핸드셰이크가 101 이 아니면 `{ status }` 를 담아 거절합니다.
 */
export function openWebSocket(url, { headers = {}, onMessage = () => {}, pin } = {}) {
  const u = new URL(url);
  const secure = u.protocol === 'wss:';
  const port = Number(u.port) || (secure ? 443 : 80);
  return new Promise((resolve, reject) => {
    const socket = secure
      ? tls.connect({ host: u.hostname, port, rejectUnauthorized: false })
      : net.connect({ host: u.hostname, port });
    const key = randomBytes(16).toString('base64');
    let handshake = Buffer.alloc(0);
    let upgraded = false;
    let pending = Buffer.alloc(0);
    let fragments = [];
    const state = { frames: 0, closed: false };

    const fail = (error) => {
      state.closed = true;
      socket.destroy();
      reject(error);
    };
    socket.setTimeout(10_000, () => { if (!upgraded) fail(new Error('websocket handshake timeout')); });
    socket.once(secure ? 'secureConnect' : 'connect', () => {
      if (secure && pin && socket.getPeerCertificate().fingerprint256 !== pin) {
        return fail(new Error(`certificate fingerprint mismatch: expected ${pin}`));
      }
      const lines = [
        `GET ${u.pathname}${u.search} HTTP/1.1`,
        `Host: ${u.host}`,
        'Upgrade: websocket',
        'Connection: Upgrade',
        `Sec-WebSocket-Key: ${key}`,
        'Sec-WebSocket-Version: 13',
        ...Object.entries(headers).map(([k, v]) => `${k}: ${v}`),
      ];
      socket.write(lines.join('\r\n') + '\r\n\r\n');
    });
    socket.on('error', (e) => { if (!upgraded) fail(e); });
    socket.on('close', () => {
      state.closed = true;
      if (!upgraded) reject(new Error('websocket closed before the handshake finished'));
    });

    const send = (opcode, payload = Buffer.alloc(0)) => {
      // 클라이언트 → 서버 프레임은 반드시 마스킹합니다 (RFC 6455).
      const mask = randomBytes(4);
      const head = payload.length < 126
        ? Buffer.from([0x80 | opcode, 0x80 | payload.length])
        : Buffer.from([0x80 | opcode, 0x80 | 126, payload.length >> 8, payload.length & 0xff]);
      const masked = Buffer.from(payload);
      for (let i = 0; i < masked.length; i++) masked[i] ^= mask[i % 4];
      socket.write(Buffer.concat([head, mask, masked]));
    };

    const parse = (at) => {
      for (;;) {
        if (pending.length < 2) return;
        const fin = (pending[0] & 0x80) !== 0;
        const opcode = pending[0] & 0x0f;
        let length = pending[1] & 0x7f;
        let offset = 2;
        if (length === 126) {
          if (pending.length < 4) return;
          length = pending.readUInt16BE(2);
          offset = 4;
        } else if (length === 127) {
          if (pending.length < 10) return;
          length = Number(pending.readBigUInt64BE(2));
          offset = 10;
        }
        if (pending.length < offset + length) return;
        const payload = pending.subarray(offset, offset + length);
        pending = pending.subarray(offset + length);
        if (opcode === 0x9) send(0xA, payload); // ping → pong
        else if (opcode === 0x8) { state.closed = true; socket.end(); return; }
        else if (opcode === 0x1 || opcode === 0x0) {
          fragments.push(Buffer.from(payload));
          if (fin) {
            const text = Buffer.concat(fragments).toString('utf8');
            fragments = [];
            state.frames++;
            onMessage(text, at);
          }
        }
      }
    };

    socket.on('data', (chunk) => {
      const at = process.hrtime.bigint();
      if (upgraded) {
        pending = Buffer.concat([pending, chunk]);
        parse(at);
        return;
      }
      handshake = Buffer.concat([handshake, chunk]);
      const end = handshake.indexOf('\r\n\r\n');
      if (end < 0) return;
      const head = handshake.subarray(0, end).toString('latin1');
      const status = Number(/^HTTP\/1\.1 (\d+)/.exec(head)?.[1]);
      if (status !== 101) return fail(Object.assign(new Error(`websocket handshake HTTP ${status}`), { status }));
      const accept = createHash('sha1').update(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
      if (!head.toLowerCase().includes(`sec-websocket-accept: ${accept.toLowerCase()}`)) {
        return fail(new Error('websocket handshake: bad Sec-WebSocket-Accept'));
      }
      upgraded = true;
      socket.setTimeout(0);
      pending = handshake.subarray(end + 4);
      resolve({
        state,
        fingerprint: secure ? socket.getPeerCertificate().fingerprint256 : null,
        close() { if (!state.closed) { send(0x8); socket.end(); } },
      });
      parse(at);
    });
  });
}
