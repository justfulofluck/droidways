package com.example.screenagent

/** Edit these before installing on a real phone / emulator. */
object Config {
    // Live server (HTTPS/WSS) domain.
    const val WS_URL = "wss://test.blueglobal.qzz.io/ws"
    const val UPLOAD_URL = "https://test.blueglobal.qzz.io/upload"

    // Must match DEVICE_TOKEN in server/.env
    const val TOKEN = "change-me-token"

    const val MAX_RECORDING_MS = 10 * 60 * 1000L
    const val HEARTBEAT_INTERVAL_MS = 10_000L
    const val HEARTBEAT_TIMEOUT_MS = 30_000L

    // Accessibility screenshots are rate-limited (min 333ms) -> ~2.5 fps.
    // 480p (portrait): 480 wide x 1040 tall for readable fonts. (320 -> tiny, 2340 -> full HD)
    const val TARGET_HEIGHT = 1040
    const val CAPTURE_INTERVAL_MS = 400L
    const val TARGET_FPS = 3
    const val BIT_RATE = 2_000_000
    const val I_FRAME_INTERVAL_SEC = 1
}
