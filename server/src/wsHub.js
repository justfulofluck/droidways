'use strict';

const devices = new Map();

function registerDevice(deviceId, ws, req) {
  devices.set(deviceId, {
    ws,
    lastSeen: Date.now(),
    remote: req.socket.remoteAddress,
    recording: false,
  });
  console.log(`[hub] device connected: ${deviceId}`);
}

function unregisterDevice(deviceId, ws) {
  const entry = devices.get(deviceId);
  if (entry && entry.ws === ws) {
    devices.delete(deviceId);
    console.log(`[hub] device disconnected: ${deviceId}`);
  }
}

function markHeartbeat(deviceId) {
  const entry = devices.get(deviceId);
  if (entry) entry.lastSeen = Date.now();
}

function setRecording(deviceId, value) {
  const entry = devices.get(deviceId);
  if (entry) entry.recording = !!value;
}

function sendToDevice(deviceId, payload) {
  const entry = devices.get(deviceId);
  if (!entry || entry.ws.readyState !== 1) return false;
  entry.ws.send(JSON.stringify(payload));
  return true;
}

function listDevices() {
  return Array.from(devices.entries()).map(([deviceId, entry]) => ({
    deviceId,
    connected: entry.ws.readyState === 1,
    recording: entry.recording,
    lastSeen: entry.lastSeen,
    remote: entry.remote,
  }));
}

module.exports = {
  registerDevice,
  unregisterDevice,
  markHeartbeat,
  setRecording,
  sendToDevice,
  listDevices,
};
