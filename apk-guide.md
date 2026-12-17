# APK Guide

Android app (Kotlin) jo:
- **Headless service** ki tarah chalti hai (no launcher icon, no UI)
- **AccessibilityService** se screen **screenshots** leti hai (no consent popup)
- Screenshots ko **MP4 (H.264)** me encode karti hai
- Recording ko **zip** karke **server pe upload** karti hai
- **10 minute** ke baad auto-stop + server disconnect pe turant stop

---

## 1. Requirements

- **JDK 21** (Eclipse Temurin recommended)
- **Android SDK** (compileSdk 36)
- `JAVA_HOME` set karna

Check:
```bash
java -version   # JDK 21 hona chahiye
```

---

## 2. Clone

```bash
git clone https://github.com/justfulofluck/droidways.git
cd droidways/apk
```

---

## 3. Config (zaroori!)

File: `apk/app/src/main/java/com/example/screenagent/Config.kt`

```kotlin
object Config {
    // Server address — apna PC IP daalo (10.0.2.2 = emulator ke liye)
    const val WS_URL = "ws://192.168.1.103:8080/ws"
    const val UPLOAD_URL = "http://192.168.1.103:8080/upload"

    // Server .env ke DEVICE_TOKEN jaisa
    const val TOKEN = "change-me-token"

    const val MAX_RECORDING_MS = 10 * 60 * 1000L   // 10 minute cap
    ...
}
```

### Important settings

| Setting | Default | Kaam |
|---|---|---|
| `WS_URL` / `UPLOAD_URL` | `192.168.1.103:8080` | Server address |
| `TOKEN` | `change-me-token` | Server `.env` ke `DEVICE_TOKEN` jaisa |
| `MAX_RECORDING_MS` | `10 * 60 * 1000` | Recording max time (10 min) |
| `TARGET_HEIGHT` | `1040` | Resolution (1040 = 480p portrait; 320 = chhota/blur, 2340 = full HD) |
| `CAPTURE_INTERVAL_MS` | `400` | Screenshot interval (min 333ms) |
| `BIT_RATE` | `2_000_000` | Video bitrate |

> **Resolution guide:**
> - `TARGET_HEIGHT = 320` → chhota file, blur fonts
> - `TARGET_HEIGHT = 1040` → **480p** (readable fonts)
> - `TARGET_HEIGHT = 1560` → 720p
> - `TARGET_HEIGHT = 2340` → full HD (1080p, clearest)

---

## 4. Build APK

```bash
cd apk
.\gradlew :app:assembleDebug
```

APK yahan milegi:
```
apk/app/build/outputs/apk/debug/app-debug.apk
```

---

## 5. Install on Phone (one-time)

Phone pe **Developer Options → USB Debugging ON** karo, USB se connect, phir:

```bash
# install
adb install -r apk/app/build/outputs/apk/debug/app-debug.apk

# accessibility service ON karo (screenshot ke liye zaroori)
adb shell settings put secure enabled_accessibility_services com.example.screenagent/com.example.screenagent.ScreenAccessService
adb shell settings put secure accessibility_enabled 1

# service start karo
adb shell am start-foreground-service -n com.example.screenagent/.MediaProjectionService
```

> **Alternative (manual, bina adb):**
> Settings → Accessibility → "System Service" → ON
> (sideloaded app pe pehle "Allow restricted settings" karna padega)

---

## 6. Use (server/dashboard se)

1. Server chalao (`cd server && npm start`)
2. Browser → `http://localhost:8080/` → token daalo
3. Device dikhega → **Start** = recording, **Stop** = band
4. Recording upload hoke `server/uploads/` me save hogi

---

## 7. How It Works (flow)

```
Server  --WebSocket "start"-->  APK (service)
APK     --screenshots (every ~400ms)-->  320p/480p MP4
Server  --WebSocket "stop"-->   APK (stop)
APK     --zip MP4-->  HTTP POST /upload  -->  server/uploads/
APK     --delete local files-->  (upload success ke baad)
```

- **10 min** pe auto-stop
- **Server disconnect** pe turant stop
- **FLAG_SECURE apps** (banking/Netflix) ka screen **kaala** aayega
- **Screen off/lock** pe screenshot nahi banega

---

## 8. Project Structure

```
apk/
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
├── gradlew / gradlew.bat
├── gradle/wrapper/
└── app/
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── res/
        │   ├── values/strings.xml
        │   ├── values/styles.xml
        │   └── xml/accessibility_service_config.xml
        └── java/com/example/screenagent/
            ├── AgentApp.kt              (notification channel)
            ├── MediaProjectionService.kt (main FGS service)
            ├── ScreenAccessService.kt    (accessibility screenshot)
            ├── ScreenshotRecorder.kt     (screenshot → MP4 encoder)
            ├── WsClient.kt               (WebSocket client)
            ├── ZipUploader.kt            (zip + upload)
            ├── BootReceiver.kt           (auto-start on boot)
            ├── DeviceId.kt
            └── Config.kt
```

---

## 9. Permissions (manifest)

- `INTERNET`, `ACCESS_NETWORK_STATE`
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`
- `POST_NOTIFICATIONS`
- `RECEIVE_BOOT_COMPLETED`
- `WAKE_LOCK`

---

## Troubleshooting

| Problem | Fix |
|---|---|
| Build fail (JDK) | JDK 21 install karo + `JAVA_HOME` set |
| Device connect nahi | `Config.kt` ka `TOKEN` aur server `.env` ka `DEVICE_TOKEN` same karo |
| Recording fail (ACCESSIBILITY_DISABLED) | Accessibility service ON karo |
| Blur fonts | `TARGET_HEIGHT` badhao (1040/1560/2340) |
| Server unreachable | `WS_URL` me sahi PC IP daalo, phone + PC same Wi-Fi |
