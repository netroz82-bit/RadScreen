'use strict';

const http = require('node:http');
const WebSocket = require('ws');

const PORT = Number(process.env.PORT || 10000);
const WS_PATH = '/ws';
const MAX_PAYLOAD = 16 * 1024 * 1024;
const REQUEST_WINDOW_MS = 60_000;
const MAX_REQUESTS_PER_WINDOW = 12;

// Active devices only. Pairing keys and stream data are never written to disk.
const devices = new Map();
const pendingByRequester = new Map(); // requesterId -> targetId
const pendingByTarget = new Map();    // targetId -> requesterId
const requestTimesByIp = new Map();

const server = http.createServer((req, res) => {
  if (req.url === '/' || req.url === '/health') {
    res.writeHead(200, { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' });
    res.end(JSON.stringify({ service: 'RadScreen relay', status: 'ok', websocket: WS_PATH }));
    return;
  }
  res.writeHead(404, { 'content-type': 'text/plain; charset=utf-8' });
  res.end('Not found');
});

const wss = new WebSocket.Server({ server, path: WS_PATH, maxPayload: MAX_PAYLOAD, perMessageDeflate: false });

function sendJson(client, obj) {
  if (client && client.ws && client.ws.readyState === WebSocket.OPEN) {
    client.ws.send(JSON.stringify(obj));
    return true;
  }
  return false;
}

function validId(id) { return typeof id === 'string' && /^\d{4}$/.test(id); }
function validKey(key) { return typeof key === 'string' && key.length >= 24 && key.length <= 128; }

function clearPending(requesterId, targetId, notifyTarget, message) {
  if (pendingByRequester.get(requesterId) === targetId) pendingByRequester.delete(requesterId);
  if (pendingByTarget.get(targetId) === requesterId) pendingByTarget.delete(targetId);
  if (notifyTarget) {
    const target = devices.get(targetId);
    if (target) sendJson(target, message || { t: 'cancel', from: requesterId });
  }
}

function endPair(client, notifyPeer = true) {
  const peer = client && client.peer;
  if (!peer) return;
  client.peer = null;
  if (peer.peer === client) peer.peer = null;
  if (notifyPeer) sendJson(peer, { t: 'bye' });
}

function requestAllowed(ip) {
  const now = Date.now();
  const old = (requestTimesByIp.get(ip) || []).filter(t => now - t < REQUEST_WINDOW_MS);
  if (old.length >= MAX_REQUESTS_PER_WINDOW) {
    requestTimesByIp.set(ip, old);
    return false;
  }
  old.push(now);
  requestTimesByIp.set(ip, old);
  return true;
}

function detach(client) {
  if (!client || client.detached) return;
  client.detached = true;

  endPair(client, true);

  const targetId = pendingByRequester.get(client.id);
  if (targetId) clearPending(client.id, targetId, true, { t: 'cancel', from: client.id });

  const requesterId = pendingByTarget.get(client.id);
  if (requesterId) {
    clearPending(requesterId, client.id, false);
    const requester = devices.get(requesterId);
    if (requester) sendJson(requester, { t: 'err', r: 'دستگاه مقابل قطع شد' });
  }

  if (client.id && devices.get(client.id) === client) devices.delete(client.id);
}

wss.on('connection', (ws, req) => {
  const ip = (req.headers['x-forwarded-for'] || req.socket.remoteAddress || 'unknown').toString().split(',')[0].trim();
  const client = { ws, id: null, key: null, name: 'Android', ip, peer: null, detached: false, ready: false };
  ws.client = client;

  ws.on('message', (data, isBinary) => {
    if (isBinary) {
      if (client.ready && client.peer && client.peer.ready && client.peer.ws.readyState === WebSocket.OPEN) {
        client.peer.ws.send(data, { binary: true });
      }
      return;
    }

    let msg;
    try { msg = JSON.parse(data.toString()); } catch (_) { return; }
    if (!msg || typeof msg.t !== 'string') return;

    // First application message must authenticate/register this device.
    if (!client.ready) {
      if (msg.t !== 'hello' || !validId(msg.id) || !validKey(msg.key)) {
        sendJson(client, { t: 'err', r: 'اطلاعات ثبت دستگاه نامعتبر است' });
        ws.close(1008, 'invalid hello');
        return;
      }
      const existing = devices.get(msg.id);
      if (existing && existing !== client) {
        if (existing.key === msg.key) {
          // Same installation reconnecting: retire its previous socket.
          try { existing.ws.close(4001, 'replaced by reconnect'); } catch (_) {}
          detach(existing);
        } else {
          sendJson(client, { t: 'taken' });
          ws.close(1008, 'id taken');
          return;
        }
      }
      client.id = msg.id;
      client.key = msg.key;
      client.name = (typeof msg.name === 'string' && msg.name.trim() ? msg.name.trim() : 'Android').slice(0, 40);
      client.ready = true;
      devices.set(client.id, client);
      sendJson(client, { t: 'ready' });
      return;
    }

    if (msg.t === 'req') {
      const targetId = String(msg.to || '');
      if (!validId(targetId) || targetId === client.id) {
        sendJson(client, { t: 'err', r: 'کد دستگاه نامعتبر است' });
        return;
      }
      if (!requestAllowed(client.ip)) {
        sendJson(client, { t: 'err', r: 'تعداد درخواست‌ها زیاد است؛ کمی بعد دوباره تلاش کنید' });
        return;
      }
      if (client.peer || pendingByRequester.has(client.id) || pendingByTarget.has(client.id)) {
        sendJson(client, { t: 'err', r: 'این دستگاه در حال استفاده است' });
        return;
      }
      const target = devices.get(targetId);
      if (!target || !target.ready || target.ws.readyState !== WebSocket.OPEN) {
        sendJson(client, { t: 'err', r: 'دستگاه با این کد آنلاین نیست' });
        return;
      }
      if (target.peer || pendingByRequester.has(targetId) || pendingByTarget.has(targetId)) {
        sendJson(client, { t: 'err', r: 'دستگاه مقابل مشغول است' });
        return;
      }
      pendingByRequester.set(client.id, targetId);
      pendingByTarget.set(targetId, client.id);
      sendJson(target, { t: 'req', from: client.id, name: client.name });
      return;
    }

    if (msg.t === 'cancel') {
      const targetId = String(msg.to || '');
      if (pendingByRequester.get(client.id) === targetId) {
        clearPending(client.id, targetId, true, { t: 'cancel', from: client.id });
      }
      return;
    }

    if (msg.t === 'acc' || msg.t === 'rej') {
      const requesterId = String(msg.to || '');
      if (pendingByTarget.get(client.id) !== requesterId || pendingByRequester.get(requesterId) !== client.id) return;
      const requester = devices.get(requesterId);
      if (!requester || !requester.ready || requester.ws.readyState !== WebSocket.OPEN) {
        clearPending(requesterId, client.id, false);
        sendJson(client, { t: 'err', r: 'درخواست‌کننده قطع شده است' });
        return;
      }
      if (msg.t === 'rej') {
        clearPending(requesterId, client.id, false);
        sendJson(requester, { t: 'rej', r: String(msg.r || 'درخواست رد شد').slice(0, 100) });
        return;
      }
      clearPending(requesterId, client.id, false);
      client.peer = requester;
      requester.peer = client;
      sendJson(requester, { t: 'acc' });
      return;
    }

    if (msg.t === 'bye') {
      endPair(client, true);
      const targetId = pendingByRequester.get(client.id);
      if (targetId) clearPending(client.id, targetId, true, { t: 'cancel', from: client.id });
      const requesterId = pendingByTarget.get(client.id);
      if (requesterId) {
        clearPending(requesterId, client.id, false);
        const requester = devices.get(requesterId);
        if (requester) sendJson(requester, { t: 'bye' });
      }
    }
  });

  ws.on('close', () => detach(client));
  ws.on('error', () => detach(client));
});

// Heartbeat removes dead sockets. Android clients also send WebSocket keepalives.
const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (ws.isAlive === false) { ws.terminate(); continue; }
    ws.isAlive = false;
    try { ws.ping(); } catch (_) { ws.terminate(); }
  }
}, 25_000);

wss.on('connection', ws => {
  ws.isAlive = true;
  ws.on('pong', () => { ws.isAlive = true; });
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`RadScreen relay listening on ${PORT}; WebSocket path ${WS_PATH}`);
});

function shutdown() {
  clearInterval(heartbeat);
  for (const ws of wss.clients) {
    try { ws.close(1001, 'server restarting'); } catch (_) {}
  }
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 5_000).unref();
}
process.on('SIGTERM', shutdown);
process.on('SIGINT', shutdown);
