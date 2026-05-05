# glass-bridge

Phone-side companion for [`glass-notify`](../glass-notify). Holds a persistent
Bluetooth RFCOMM link to Glass and forwards notifications and GPS to it. Also
exposes the original glass-notify HTTP API on the **phone**, so existing LAN
senders only need to swap the host.

## What it does

- Pairs with one Glass device (picked from the bonded list).
- Captures phone notifications via a `NotificationListenerService` and forwards them.
- Optionally publishes the phone's last-known location to Glass on a timer (default 60 min).
- Runs an HTTP server on **port 9876** (`/notify`, `/location`) that mirrors the old glass-notify API and forwards each request over BT.
- Survives reboots: a `BootReceiver` re-arms the bridge and the GPS alarm if they were on.
- Foreground service keeps the BT socket alive while the phone sleeps; reconnects with exponential backoff (1s -> 30s).

## Setup

1. Pair Glass once in Android **Settings -> Bluetooth**.
2. Build and install:

   ```bash
   ./gradlew assembleDebug
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

3. Open Glass Bridge on the phone:
   - Tap **Choose...** and pick Glass.
   - Grant Bluetooth, location, and notification-listener access when prompted.
   - Tap **Start link**.
   - (Optional) tap **Start GPS** to forward the phone's location every N minutes.
4. Hit **Send Test Notification** — you should see it appear on Glass.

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
```

## Architecture

- `BridgeService` — foreground service, owns the RFCOMM socket and outbound queue. Reconnects on failure.
- `HttpServer` — port-9876 HTTP/1.1 server, drops requests onto `BridgeService.enqueue`.
- `NotificationCaptureService` — `NotificationListenerService` that mirrors phone notifications.
- `LocationAlarmReceiver` — `AlarmManager`-driven periodic GPS push.
- `BootReceiver` — restores bridge + GPS alarm on boot / app upgrade.
- `MainActivity` — UI: device picker, start/stop, GPS toggle, test, live status, log.

## Wire protocol

See `Wire.java` (mirrored on the Glass side). Service UUID
`c84c25fc-7fda-4c1d-89e6-bb5f1f9b8c3a`, frames are
`4-byte big-endian length + UTF-8 JSON`, max 64 KB. Messages are tagged with
a `type` field (`notify`, `location`, more in the future).
