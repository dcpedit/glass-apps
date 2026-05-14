# glass-bridge

Phone-side companion for [`glass-notify`](../glass-notify). Holds a persistent
Bluetooth RFCOMM link to Glass and forwards notifications, GPS, and
time-sync frames over it. Also exposes the original glass-notify HTTP API on
the **phone**, so existing LAN senders only need to swap the host.

## What it does

- Pairs with one Glass device (picked from the bonded list).
- Captures phone notifications via a `NotificationListenerService` and forwards them over BT.
- Optionally publishes the phone's last-known location to Glass on a timer. Interval is editable in the UI (default 60 min, minimum 1 min); changes reschedule the alarm on the fly.
- Pushes the phone's current `millis` + `tz` to Glass on every BT connect, then again hourly while linked. There's also a manual **Push Time** button.
- Remote-controls the Glass WiFi radio: **WiFi On** / **WiFi Off** buttons send a `wifi` frame over BT. Off also clears `Settings.Global.wifi_scan_always_enabled` so `wpa_supplicant` stops background scans — useful when Glass can't reach a known network and is draining battery.
- Runs an HTTP server on **port 9876** (`/notify`, `/location`, `/wifi`) that mirrors the old glass-notify API and forwards each request over BT.
- Survives reboots: a `BootReceiver` re-arms the bridge and the GPS alarm if they were on.
- Foreground service keeps the BT socket alive while the phone sleeps; reconnects with exponential backoff (1s → 30s).
- Bounded outbound queue (50 entries, newest-wins eviction) so an unattended overnight BT outage can't produce a flood of stale cards on reconnect.

## Setup

1. Pair Glass once in Android **Settings → Bluetooth**.
2. Build and install:

   ```bash
   ./gradlew assembleDebug
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

3. Open Glass Bridge on the phone:
   - Tap **Choose…** and pick Glass.
   - Grant Bluetooth, location, and notification-listener access when prompted.
   - On first launch a system dialog asks "Glass Bridge wants to ignore battery optimizations" — allow it.
   - Tap **Battery** in the setup row to flip OnePlus's "Allow background activity" toggle (see below — this is required on OnePlus / OxygenOS / ColorOS).
   - Tap **Start link**.
   - (Optional) tap **Start GPS** to forward the phone's location every N minutes.
4. Hit **Send Test Notification** — you should see it appear on Glass, accompanied by the standard reveal animation and `Sounds.SUCCESS` chime.
5. (Optional) Hit **Push Time** to manually trigger a clock-sync frame. Useful after the phone's timezone changes or after travelling, instead of waiting for the next hourly auto-push.
6. (Optional) Hit **WiFi Off** / **WiFi On** to remotely toggle the Glass WiFi radio over the BT link.

### Disable battery optimization (OnePlus / OxygenOS / ColorOS)

OnePlus phones run an aggressive process governor (`OplusHansManager`) that
freezes background apps whenever they go idle. While the BT socket is up the
bridge is protected (`importance=bt`), but the moment the link drops the
governor freezes the process and it can't reconnect on its own — notifications
back up until you next open the app. Telltale logcat:

```
OplusHansManager: uid=10276, pkg=com.glassbridge cannot transition from M to F, importance=bt
```

Whitelist Glass Bridge in both places:

1. **Settings → Apps → Glass Bridge → Battery → Allow background activity**
   (toggle on / "do not restrict background activity").
2. **Settings → Battery → Advanced → Optimize battery use → Glass Bridge →
   Don't optimize**.

Both are required — the first lets the process keep running when the screen is
off, the second prevents Doze / standby buckets from shutting it down on a
longer timer.

If your OxygenOS build also exposes an **Auto-launch** / **Startup manager**,
enable Glass Bridge there too. Pinning the bridge in the recents switcher (long
press → lock) is a useful belt-and-suspenders on stricter builds.

The **Battery** button on the bridge UI automates what it can: if the app isn't
yet Doze-whitelisted it fires the one-tap system dialog; otherwise it
deep-links to the per-app settings screen where the OEM-specific toggles live.

## HTTP API (forwarded to Glass)

Identical schema to the old glass-notify HTTP API. The phone IP is shown in the
status screen.

```bash
# Notify
curl -X POST http://<phone-ip>:9876/notify \
  -H "Content-Type: application/json" \
  -d '{"app":"MyApp","title":"Build done","text":"All tests passed."}'

# Location
curl -X POST http://<phone-ip>:9876/location \
  -H "Content-Type: application/json" \
  -d '{"lat":47.6062,"lon":-122.3321,"alt":56.0,"acc":12.5}'

# WiFi radio (Glass-side)
curl -X POST http://<phone-ip>:9876/wifi \
  -H "Content-Type: application/json" \
  -d '{"enabled":false}'
```

## Architecture

```
NotificationCaptureService ──┐
HttpServer (port 9876) ──────┤
MainActivity (Test, Push     │
   Time, GPS toggle,         │
   WiFi on/off) ─────────────┤
                             ▼
                       BridgeService (foreground)
                       - LinkedBlockingQueue (cap 50, newest-wins)
                       - writer thread: connect → drain queue
                       - reader thread: detect EOF / kick reconnect
                       - on connect: send a `time` frame
                       - every 60min while linked: send a `time` frame
                       - backoff 1s → 30s on socket error
                             │
                             ▼
                       RFCOMM (UUID c84c25fc-…)
                             │
                             ▼
                          Glass
```

Files:

- [`BridgeService`](app/src/main/java/com/glassbridge/BridgeService.java) — foreground service, owns the RFCOMM socket and outbound queue. Actions: `ACTION_START`, `ACTION_STOP`, `ACTION_SEND`, `ACTION_RECONNECT`, `ACTION_TIME_SYNC`. Reconnects on failure.
- [`HttpServer`](app/src/main/java/com/glassbridge/HttpServer.java) — port-9876 HTTP/1.1 server, drops requests onto `BridgeService.enqueue`.
- [`NotificationCaptureService`](app/src/main/java/com/glassbridge/NotificationCaptureService.java) — `NotificationListenerService` that mirrors phone notifications. Filters out ongoing + group-summary notifications.
- [`LocationAlarmReceiver`](app/src/main/java/com/glassbridge/LocationAlarmReceiver.java) — `AlarmManager`-driven periodic GPS push.
- [`BootReceiver`](app/src/main/java/com/glassbridge/BootReceiver.java) — restores bridge + GPS alarm on boot / app upgrade.
- [`MainActivity`](app/src/main/java/com/glassbridge/MainActivity.java) — UI: device picker, start/stop, GPS toggle + interval editor, Test, Push Time, WiFi on/off, Battery / Notif access / BT settings deep-links, live status, log.

## Wire protocol

See [`Wire.java`](app/src/main/java/com/glassbridge/Wire.java) (mirrored on the Glass side). Service UUID
`c84c25fc-7fda-4c1d-89e6-bb5f1f9b8c3a`, frames are
`4-byte big-endian length + UTF-8 JSON`, max 64 KB. Messages are tagged with
a `type` field. Current kinds:

- `notify` — `{ app, title, text, time }`
- `location` — `{ lat, lon, alt, acc, time }`
- `time` — `{ millis, tz }`
- `wifi` — `{ enabled }` — toggle Glass-side WiFi radio

`type` is a string discriminator, so new message kinds drop in without
breaking older receivers.

## Diagnostics

- Bridge state line in the UI status pane: `STOPPED`, `CONNECTING`, `CONNECTED`, `DISCONNECTED`, plus the reason.
- `adb logcat | grep BridgeService` — connect attempts, state transitions, queue depth on send.
- `adb logcat | grep OplusHansManager.*glassbridge` — confirms whether the OnePlus governor is trying to freeze the process and what's blocking it.
