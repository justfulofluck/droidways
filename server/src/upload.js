'use strict';

require('dotenv').config();
const fs = require('fs');
const path = require('path');
const Busboy = require('busboy');

const UPLOAD_DIR = path.resolve(process.env.UPLOAD_DIR || 'uploads');
fs.mkdirSync(UPLOAD_DIR, { recursive: true });

function json(res, code, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(code, { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) });
  res.end(body);
}

function safe(value) {
  return String(value || 'unknown').replace(/[^a-zA-Z0-9_-]/g, '_');
}

function handleUpload(req, res, deviceToken) {
  let deviceId;
  let sessionId;
  let token;
  let fileSeen = false;
  let tooLarge = false;
  const chunks = [];

  let bb;
  try {
    bb = Busboy({ headers: req.headers, limits: { fileSize: 100 * 1024 * 1024, fields: 10 } });
  } catch (e) {
    return json(res, 400, { ok: false, error: 'invalid multipart request' });
  }

  bb.on('field', (name, value) => {
    if (name === 'deviceId') deviceId = value;
    if (name === 'sessionId') sessionId = value;
    if (name === 'token') token = value;
  });

  bb.on('file', (name, stream) => {
    if (name !== 'file') {
      stream.resume();
      return;
    }
    fileSeen = true;
    stream.on('data', (chunk) => chunks.push(chunk));
    stream.on('limit', () => { tooLarge = true; });
  });

  bb.on('error', () => {
    if (!res.writableEnded) json(res, 400, { ok: false, error: 'upload parse error' });
  });

  bb.on('finish', () => {
    if (res.writableEnded) return;
    if (token !== deviceToken) return json(res, 401, { ok: false, error: 'unauthorized' });
    if (!deviceId || !sessionId || !fileSeen) {
      return json(res, 400, { ok: false, error: 'missing deviceId, sessionId or file' });
    }
    if (tooLarge) return json(res, 413, { ok: false, error: 'file too large' });

    const fileId = `${safe(deviceId)}__${safe(sessionId)}.zip`;
    const data = Buffer.concat(chunks);
    fs.writeFileSync(path.join(UPLOAD_DIR, fileId), data);
    console.log(`[upload] ${fileId} (${data.length} bytes)`);
    json(res, 200, { ok: true, fileId, sizeBytes: data.length });
  });

  req.pipe(bb);
}

module.exports = { handleUpload };
