'use strict';

require('dotenv').config();
const http = require('http');

const PORT = Number(process.env.PORT || 8080);
const ADMIN_TOKEN = process.env.ADMIN_TOKEN || 'admin-change-me';

function request(method, pathName, body) {
  const data = body ? JSON.stringify(body) : null;
  const options = {
    hostname: '127.0.0.1',
    port: PORT,
    path: pathName,
    method,
    headers: {
      'x-admin-token': ADMIN_TOKEN,
      ...(data ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(data) } : {}),
    },
  };
  return new Promise((resolve, reject) => {
    const req = http.request(options, (res) => {
      let raw = '';
      res.on('data', (chunk) => { raw += chunk; });
      res.on('end', () => resolve(JSON.parse(raw || '{}')));
    });
    req.on('error', reject);
    if (data) req.write(data);
    req.end();
  });
}

(async () => {
  const [command, deviceId, sessionId] = process.argv.slice(2);

  if (command === 'devices') {
    const result = await request('GET', '/api/devices');
    console.log(JSON.stringify(result, null, 2));
    return;
  }

  if (command === 'start' || command === 'stop') {
    if (!deviceId) {
      console.error(`usage: node src/cli.js ${command} <deviceId> [sessionId]`);
      process.exit(1);
    }
    const payload = { deviceId, command, token: ADMIN_TOKEN };
    if (command === 'start') {
      payload.sessionId = sessionId || `session-${Date.now()}`;
    } else if (sessionId) {
      payload.sessionId = sessionId;
    }
    const result = await request('POST', '/api/command', payload);
    console.log(JSON.stringify(result, null, 2));
    return;
  }

  console.log('usage: node src/cli.js devices | start <deviceId> | stop <deviceId>');
})().catch((e) => {
  console.error(e.message);
  process.exit(1);
});
