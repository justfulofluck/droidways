# Screen Recording Agent — Project Plan

## Goal
Two-part system:
- **APK (Android agent):** background-only service, no launcher icon/UI. On server command, records the screen at 320p for a maximum of 1 hour, packs the recording into a `.zip`, uploads it to the server, then deletes the local copy.
- **Server (Node.js):** sends START/STOP commands over WebSocket, receives uploaded `.zip` files.

> Latest Android support is a first-class requirement. Native **Kotlin** is used for the APK (Flutter is not used — there is no UI, and MediaProjection/FGS APIs need direct native access).

---

## 0. Toolchain / Dependencies

### Already installed on this PC
- Android SDK: `C:\Users\DELL\AppData\Local\Android\Sdk`
  - platforms: 31, 33, 34, 35, 36, 37
  - build-tools: 30.0.3 … 36.1.0
- adb 36.0.0, Android Studio, emulator, NDK, cmdline-tools
- Gradle wrapper caches: 8.10.2 / 9.1.0 / 9.3.1
- Node.js 24.19.0 + npm 11.4.2
- Python 3.13.5 / 3.14.5 + pip (backup only)
- Flutter/Dart installed but **not used**

### To install
1. **JDK 21 (Eclipse Temurin, Windows x64)** — `java`/`javac` are currently missing from PATH, and Android Studio's bundled `jbr` has no `java.exe`.
   - Install MSI silently or via `winget`/`choco`, then set:
     - `JAVA_HOME=C:\Program Files\Eclipse Adoptium\jdk-21...`
     - `Path += %JAVA_HOME%\bin`
   - Verify: `java -version` and `javac -version`.

### Server npm packages (installed in `server/`)
- `ws` — WebSocket server/client
- `busboy` — streaming multipart file upload parser
- `dotenv` — config from `.env`

---

## 1. Architecture

```
[ Server (Node.js) ]  --WebSocket (commands + heartbeat)-->  [ APK agent ]
        ^                                                        |
        |-------------- HTTP POST /upload (.zip) -----------------|
```

### Communication contract (WebSocket, JSON)
Client → Server:
- `hello` — `{ deviceId, appVersion, status }`
- `heartbeat` — `{ ts }` (every 10s)
- `recording.started` — `{ sessionId, startedAt }`
- `recording.stopped` — `{ sessionId, reason, fileId, sizeBytes }`

Server → Client:
- `command.start` — `{ sessionId, maxDurationMs: 3600000 }`
- `command.stop` — `{ sessionId }`
- `heartbeat.ack`

**Auth:** per-device token in connection query/header; TLS (`wss`/`https`) recommended for real use.

### Upload contract
- `POST /upload` — multipart fields: `deviceId`, `sessionId`, `token`, file (`.zip`)
- Server validates token + session, saves to `uploads/<deviceId>/<sessionId>.zip`, replies `{ ok: true, fileId }`
- APK deletes the local file **only after a successful ack**. Failed uploads stay in a pending queue for retry.

---

## 2. APK (Kotlin) — components

| Component | Responsibility |
|---|---|
| `AgentApp` | Application class; init prefs/device id |
| `MediaProjectionService` | Foreground service (`foregroundServiceType="mediaProjection"`), owns WebSocket client, recording state machine and uploader |
| `ScreenCaptureManager` | MediaProjection + VirtualDisplay + MediaCodec (H.264) + MediaMuxer → MP4 at 320p |
| `RecordingSession` | Owns encoder, muxer, file paths, timer; stop() flushes and finalizes MP4 |
| `ZipUploader` | Zips MP4 → `.zip`, uploads with retry/backoff, deletes local files on ack |
| `CommandHandler` | Parses START/STOP, enforces one-session-at-a-time and 1-hour cap |
| `HiddenConsentActivity` | Transparent, no launcher intent filter; calls `MediaProjectionManager.createScreenCaptureIntent()` when consent is required |
| `BootReceiver` | `BOOT_COMPLETED` + `MY_PACKAGE_REPLACED` → start the service |
| `WsClient` | Connect, reconnect with backoff, heartbeat, message dispatch |

### 2.1 Permissions (manifest)
- `INTERNET`, `ACCESS_NETWORK_STATE`
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION` (Android 14+)
- `POST_NOTIFICATIONS` (Android 13+, runtime request)
- `RECEIVE_BOOT_COMPLETED`
- `WAKE_LOCK` (optional, to keep CPU awake during recording)
- `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (optional, prompt only)
- No storage permission needed: files live in app-specific `filesDir`.

### 2.2 No icon / no UI
- **No** activity with `MAIN`/`LAUNCHER` intent filter → no launcher icon.
- Foreground service still needs a persistent notification (Android 8+) — keep it minimal and silent; this cannot be removed by the OS rules.
- `HiddenConsentActivity` uses a transparent theme and is started with `FLAG_ACTIVITY_NEW_TASK` only when system consent is needed.

### 2.3 Recording pipeline
1. `MediaCodec` configured for H.264, width/height scaled to **320p** (e.g. 480×320 at device aspect ratio; cap bitrate ~800 kbps–1.5 Mbps).
2. `MediaProjection.createVirtualDisplay(..., codec.createInputSurface(), ...)`
3. `MediaMuxer` writes MP4 to `filesDir/recordings/<sessionId>.mp4`.
4. On stop: drain encoder → stop muxer → release VirtualDisplay/MediaProjection → close file.
5. `java.util.zip.ZipOutputStream` → `filesDir/outbox/<sessionId>.zip`.
6. Upload; on 2xx ack delete `.mp4` and `.zip`.

### 2.4 Stop conditions (all paths lead to finalize → zip → upload → delete)
- `command.stop` from server
- **60-minute timer** from session start (`Handler`/`CountDownTimer`, capped at 3600000 ms)
- **Server disconnect** — WebSocket close/error or heartbeat timeout (e.g. 3 missed pongs) → stop immediately
- `MediaProjection.Callback.onStopped()` (user stops via system screen-share chip)
- Error (encoder failure / storage full / app process killed)

### 2.5 Android-version gotchas (must handle)
- **Android 14+**: each MediaProjection instance is single-use and requires a fresh user consent dialog. A completely silent "server says record → start instantly" flow is **not possible** on stock Android without prior consent. Plan: first START after boot/install opens the hidden consent Activity once; subsequent sessions within the same projection reuse the token; after it ends, a new consent is needed. Document this limitation clearly.
- **Android 13+**: `POST_NOTIFICATIONS` runtime permission before FGS notification.
- **Android 12+**: background FGS start restrictions — use boot receiver / WorkManager expedited path; keep the service alive with a foreground notification.
- **Android 8–12**: notification channel required.
- `minSdk 26`, `targetSdk` latest installed (36/37). Test on a physical device with latest Android.

---

## 3. Server (Node.js) — components

```
server/
  package.json        (ws, busboy, dotenv)
  .env                (PORT, TOKEN, UPLOAD_DIR, MAX_ZIP_MB)
  src/
    index.js          HTTP + WebSocket server on one port
    auth.js           token validation
    wsHub.js          device registry, heartbeat watchdog, sendCommand()
    upload.js         multipart stream → uploads/<deviceId>/<sessionId>.zip
    cli.js            admin: `node src/cli.js start <deviceId>` / `stop <deviceId>`
  uploads/            received .zip files
```

- One process serves both WebSocket endpoint (`/ws`) and `POST /upload` on the same port.
- Heartbeat watchdog marks a device offline if no heartbeat for ~30s.
- `cli.js` (or a tiny REST route) is how an operator issues START/STOP.

---

## 4. Build order (milestones)

1. **Toolchain:** install JDK 21, set `JAVA_HOME`/PATH, verify `java -version`.
2. **Android skeleton:** Gradle project, manifest permissions, service + boot receiver, no launcher icon.
3. **Connectivity:** WebSocket client, reconnect/backoff, heartbeat, device id + token.
4. **Command handling:** START/STOP parsing, single-session guard, state machine.
5. **Capture & encode:** MediaProjection consent flow, VirtualDisplay, MediaCodec/MediaMuxer, 320p MP4.
6. **Stop logic:** 60-min cap, server disconnect detection, error paths → finalize.
7. **Zip + upload + delete:** with retry queue and server ack.
8. **Server:** Node.js hub + upload endpoint + operator CLI.
9. **Testing:** physical device (latest Android), permission grants, network drop mid-recording, 1-hour cap, upload ack/delete, reinstall/reboot persistence.
10. **Hardening:** TLS, token rotation, bounded pending queue, log redaction.

---

## 5. Verification checklist
- [ ] No launcher icon; app appears only in Settings
- [ ] START command begins recording within seconds (after consent where required)
- [ ] STOP command ends recording and uploads
- [ ] 1-hour hard cap works even if server never sends STOP
- [ ] Server disconnect mid-recording auto-stops and finalizes
- [ ] Output MP4 is 320p; `.zip` arrives on server; local copies deleted after ack
- [ ] Failed upload retries and does not delete local file
- [ ] Service survives reboot / app update
- [ ] Works on latest Android device (14/15/16)
