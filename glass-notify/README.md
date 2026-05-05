# glass-notify

Glass-side receiver. Runs a small HTTP server on **port 9876** that any client on the LAN can post to — notifications and location updates.

## Features

- **Notification display:** Shows incoming notifications fullscreen with app name, title, and body. Wakes screen for 8 seconds per notification.
- **History view:** Tap to toggle — last 50 notifications with timestamps.
- **Mock GPS provider:** Publishes posted location data as a mock provider on `GPS_PROVIDER`. Other apps (e.g. glass-weather) pick up location automatically via standard `LocationManager` APIs.
- **Tilt-to-wake:** `TiltToWakeService` uses the accelerometer to detect a head-tilt-up gesture and wakes the screen.
- **Multi-sender:** Any app on the LAN can POST to the endpoints below — no persistent connection required.

## Setup

```bash
# Build and install
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk

# Enable mock locations (one-time)
adb shell settings put secure mock_location 1
```

The Glass status screen shows the listening URL (e.g. `http://192.168.1.42:9876`).

## HTTP API

All endpoints accept `POST` with `Content-Type: application/json`. The server responds with `200 OK` and `{"ok":true}` on success, or `4xx` with `{"error":"..."}` on failure.

### `POST /notify`

Show a notification on Glass.

**Body:**

| Field   | Type   | Required | Description                                     |
|---------|--------|----------|-------------------------------------------------|
| `app`   | string | no       | App name shown above the title (default: `""`) |
| `title` | string | no       | Title line (default: `""`)                      |
| `text`  | string | no       | Body text (default: `""`)                       |
| `time`  | long   | no       | Epoch millis (default: server time)             |

**Example:**

```bash
curl -X POST http://192.168.1.42:9876/notify \
  -H "Content-Type: application/json" \
  -d '{"app":"MyApp","title":"Build done","text":"All tests passed.","time":1735689600000}'
```

### `POST /location`

Update Glass's mock GPS provider with a phone-side fix. Other Glass apps consuming `LocationManager.GPS_PROVIDER` will see this location.

**Body:**

| Field  | Type   | Required | Description                       |
|--------|--------|----------|-----------------------------------|
| `lat`  | double | yes      | Latitude in decimal degrees       |
| `lon`  | double | yes      | Longitude in decimal degrees      |
| `alt`  | double | no       | Altitude in meters (default: 0)   |
| `acc`  | double | no       | Accuracy in meters (default: 0)   |
| `time` | long   | no       | Epoch millis (default: server time) |

**Example:**

```bash
curl -X POST http://192.168.1.42:9876/location \
  -H "Content-Type: application/json" \
  -d '{"lat":47.6062,"lon":-122.3321,"alt":56.0,"acc":12.5}'
```

## Architecture

- `GlassHttpServer` — minimal hand-rolled HTTP/1.1 server. Spawns one short-lived thread per request; routes by path.
- `MockGPS` — registers an Android test provider on `GPS_PROVIDER`, publishes locations received over HTTP.
- `TiltToWakeService` — standalone service with accelerometer listener, wakes screen via WakeLock.
- `NotifyActivity` — main UI, implements `GlassHttpServer.Listener`.

## Notes

- The server is open to anything on your LAN. On a shared/guest network, gate it (token header check, IP allowlist, etc.) before exposing.
- Each request is independent — there is no persistent connection and no heartbeat.
