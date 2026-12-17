# Server Guide

Node.js server jo:
- **WebSocket** se APK (phone) se juda rehta hai
- **START / STOP** commands bhejta hai
- **Recordings (.zip)** receive karke `uploads/` me save karta hai
- **Web Dashboard** deta hai (buttons se start/stop + recordings list + download)

---

## 1. Requirements

- **Node.js 18+** (recommended 20+)
- Internet (npm packages ke liye)

Check: `node --version`

---

## 2. Clone & Install

```bash
git clone https://github.com/justfulofluck/droidways.git
cd droidways/server
npm install
```

---

## 3. `.env` setup

`.env.example` ko copy karke `.env` banao:

```bash
cp .env.example .env
```

`.env` me ye 4 values hoti hain:

```env
PORT=8080
DEVICE_TOKEN=change-me-token
ADMIN_TOKEN=admin-change-me
UPLOAD_DIR=uploads
```

| Key | Kaam |
|---|---|
| `PORT` | Server port (default `8080`) |
| `DEVICE_TOKEN` | APK ka token — **APK ke `Config.kt` me same hona chahiye** |
| `ADMIN_TOKEN` | CLI / API ka admin token |
| `UPLOAD_DIR` | Recordings ka folder |
| `DASHBOARD_USER` | Dashboard login username |
| `DASHBOARD_PASS` | Dashboard login password |

> ⚠️ **Token match karna zaroori hai:**
> `DEVICE_TOKEN` (`.env`) === `TOKEN` (APK `Config.kt`)
> warna phone server se connect nahi hoga.

---

## 4. Run Server

```bash
npm start
```

Output:
```
Screen-agent server listening on http://localhost:8080
```

---

## 5. Web Dashboard

Browser me kholo: **http://localhost:8080/**

1. **Login** — username/password daalo (`DASHBOARD_USER` / `DASHBOARD_PASS` `.env` se)
2. **Devices** section me connected phone dikhega (green dot = online)
3. **Start** button → recording shuru
4. **Stop** button → recording band
5. **Recordings** section me saari `.zip` files + **Download** button

Dashboard har 4 second me khud refresh hota hai.

---

## 6. CLI (alternative)

```bash
# connected devices dekhna
npm run cli -- devices

# recording start
npm run cli -- start <deviceId>

# recording stop
npm run cli -- stop <deviceId>
```

---

## 7. API Endpoints (reference)

| Method | Path | Kaam | Auth |
|---|---|---|---|
| GET | `/api/devices` | Connected devices list | `x-admin-token` |
| GET | `/api/recordings` | Recordings list | `x-admin-token` |
| GET | `/api/recordings/download?file=<name>` | Download zip | `x-admin-token` |
| POST | `/api/command` | start/stop (`{command, deviceId}`) | `x-admin-token` |
| POST | `/upload` | APK se zip receive | `DEVICE_TOKEN` |
| WS | `/ws` | APK ka WebSocket | `?token=<DEVICE_TOKEN>&deviceId=<id>` |

---

## 8. Recordings kahan save hoti hain

```
server/uploads/<deviceId>__<sessionId>.zip
```

Har zip ke andar ek `.mp4` file hoti hai.

---

## 9. Folder Structure

```
server/
├── .env                 (tokens — git me nahi jata)
├── .env.example
├── package.json
├── public/
│   └── index.html       (dashboard)
├── src/
│   ├── index.js         (HTTP + WebSocket server)
│   ├── wsHub.js         (devices registry)
│   ├── upload.js        (zip receive)
│   └── cli.js           (command-line tool)
└── uploads/             (recordings — git me nahi jata)
```

---

## Troubleshooting

| Problem | Fix |
|---|---|
| Device connect nahi ho raha | `DEVICE_TOKEN` (`.env`) aur `TOKEN` (`Config.kt`) same karo |
| Dashboard 401 (unauthorized) | Sahi `ADMIN_TOKEN` daalo |
| Port already in use | `.env` me `PORT` badlo |
