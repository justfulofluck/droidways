'use strict';

require('dotenv').config();
const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { WebSocketServer } = require('ws');
const { handleUpload } = require('./upload');
const hub = require('./wsHub');

const PORT = Number(process.env.PORT || 8080);
const DEVICE_TOKEN = process.env.DEVICE_TOKEN || 'change-me-token';
const ADMIN_TOKEN = process.env.ADMIN_TOKEN || 'admin-change-me';
const DASHBOARD_USER = process.env.DASHBOARD_USER || 'admin';
const DASHBOARD_PASS = process.env.DASHBOARD_PASS || 'admin123';
const UPLOAD_DIR = path.resolve(process.env.UPLOAD_DIR || 'uploads');
const PUBLIC_DIR = path.join(__dirname, '..', 'public');

// In-memory dashboard sessions: token -> timestamp
const sessions = new Map();

function json(res, code, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(code, { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) });
  res.end(body);
}

function isAdmin(req) {
  // Legacy admin token (CLI / scripts)
  if (req.headers['x-admin-token'] === ADMIN_TOKEN) return true;
  // Dashboard session (Bearer token from login)
  const auth = req.headers['authorization'] || '';
  if (auth.startsWith('Bearer ')) {
    const token = auth.slice(7).trim();
    if (sessions.has(token)) return true;
  }
  return false;
}

async function readJson(req) {
  let raw = '';
  for await (const chunk of req) raw += chunk;
  return JSON.parse(raw || '{}');
}

function serveStatic(res, filePath) {
  const ext = path.extname(filePath).toLowerCase();
  const types = {
    '.html': 'text/html; charset=utf-8',
    '.js': 'text/javascript; charset=utf-8',
    '.css': 'text/css; charset=utf-8',
    '.png': 'image/png',
    '.svg': 'image/svg+xml',
  };
  fs.readFile(filePath, (err, data) => {
    if (err) {
      res.writeHead(404);
      res.end('not found');
      return;
    }
    res.writeHead(200, { 'Content-Type': types[ext] || 'application/octet-stream' });
    res.end(data);
  });
}

function listRecordings() {
  if (!fs.existsSync(UPLOAD_DIR)) return [];
  return fs.readdirSync(UPLOAD_DIR)
    .filter((name) => name.endsWith('.zip'))
    .map((name) => {
      const stat = fs.statSync(path.join(UPLOAD_DIR, name));
      const [deviceId, ...rest] = name.replace(/\.zip$/, '').split('__');
      return {
        file: name,
        deviceId: deviceId || 'unknown',
        sessionId: rest.join('__') || '',
        size: stat.size,
        mtime: stat.mtimeMs,
      };
    })
    .sort((a, b) => b.mtime - a.mtime);
}

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://localhost');

  if (url.pathname === '/upload' && req.method === 'POST') {
    return handleUpload(req, res, DEVICE_TOKEN);
  }

  // Dashboard login / logout
  if (url.pathname === '/api/login' && req.method === 'POST') {
    let body;
    try {
      body = await readJson(req);
    } catch (_) {
      return json(res, 400, { ok: false, error: 'invalid json' });
    }
    if (body.username === DASHBOARD_USER && body.password === DASHBOARD_PASS) {
      const token = crypto.randomBytes(32).toString('hex');
      sessions.set(token, Date.now());
      return json(res, 200, { ok: true, token });
    }
    return json(res, 401, { ok: false, error: 'invalid credentials' });
  }

  if (url.pathname === '/api/logout' && req.method === 'POST') {
    const auth = req.headers['authorization'] || '';
    if (auth.startsWith('Bearer ')) sessions.delete(auth.slice(7).trim());
    return json(res, 200, { ok: true });
  }

  // Dashboard (frontend)
  if (url.pathname === '/' || url.pathname === '/index.html') {
    return serveStatic(res, path.join(PUBLIC_DIR, 'index.html'));
  }

  if (url.pathname === '/api/devices' && req.method === 'GET') {
    if (!isAdmin(req)) return json(res, 401, { ok: false, error: 'unauthorized' });
    return json(res, 200, { ok: true, devices: hub.listDevices() });
  }

  if (url.pathname === '/api/recordings' && req.method === 'GET') {
    if (!isAdmin(req)) return json(res, 401, { ok: false, error: 'unauthorized' });
    return json(res, 200, { ok: true, recordings: listRecordings() });
  }

  if (url.pathname === '/api/recordings/download' && req.method === 'GET') {
    if (!isAdmin(req)) return json(res, 401, { ok: false, error: 'unauthorized' });
    const name = path.basename(url.searchParams.get('file') || '');
    const filePath = path.join(UPLOAD_DIR, name);
    if (!name || !fs.existsSync(filePath)) return json(res, 404, { ok: false, error: 'not found' });
    res.writeHead(200, {
      'Content-Type': 'application/zip',
      'Content-Disposition': `attachment; filename="${name}"`,
    });
    return fs.createReadStream(filePath).pipe(res);
  }

  if (url.pathname === '/api/command' && req.method === 'POST') {
    let body;
    try {
      body = await readJson(req);
    } catch (_) {
      return json(res, 400, { ok: false, error: 'invalid json' });
    }
    if (body.token !== ADMIN_TOKEN || !isAdmin(req)) {
      return json(res, 401, { ok: false, error: 'unauthorized' });
    }
    const command = body.command === 'start' ? 'start' : body.command === 'stop' ? 'stop' : null;
    if (!command || !body.deviceId) {
      return json(res, 400, { ok: false, error: 'command and deviceId required' });
    }
    const payload = { type: command, sessionId: body.sessionId || '' };
    if (command === 'start') {
      payload.maxDurationMs = Number(body.maxDurationMs) || 600000;
    }
    const sent = hub.sendToDevice(body.deviceId, payload);
    console.log(`[command] ${command} -> ${body.deviceId} sent=${sent}`);
    return json(res, 200, { ok: sent, sent });
  }

  json(res, 404, { ok: false, error: 'not found' });
});

const wss = new WebSocketServer({ noServer: true });

server.on('upgrade', (req, socket, head) => {
  const url = new URL(req.url, 'http://localhost');
  if (url.pathname !== '/ws') {
    socket.destroy();
    return;
  }
  if (url.searchParams.get('token') !== DEVICE_TOKEN) {
    socket.write('HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n');
    socket.destroy();
    return;
  }
  wss.handleUpgrade(req, socket, head, (ws) => wss.emit('connection', ws, req));
});

wss.on('connection', (ws, req) => {
  const url = new URL(req.url, 'http://localhost');
  const deviceId = url.searchParams.get('deviceId') || 'unknown';
  hub.registerDevice(deviceId, ws, req);

  ws.on('message', (data) => {
    let message;
    try {
      message = JSON.parse(data.toString());
    } catch (_) {
      return;
    }
    if (message.type === 'heartbeat') {
      hub.markHeartbeat(deviceId);
      ws.send(JSON.stringify({ type: 'heartbeat.ack', ts: Date.now() }));
      return;
    }
    if (message.type === 'recording.started') {
      hub.setRecording(deviceId, true);
    } else if (message.type === 'recording.stopped' || message.type === 'recording.failed') {
      hub.setRecording(deviceId, false);
    }
    console.log(`[${deviceId}] ${data.toString()}`);
  });

  ws.on('close', () => hub.unregisterDevice(deviceId, ws));
  ws.on('error', () => {});
});

server.listen(PORT, () => {
  console.log(`Screen-agent server listening on http://localhost:${PORT}`);
});
