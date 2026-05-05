# glass-notify

Glass-side receiver. Listens on a Bluetooth RFCOMM service so the phone-side
[`glass-bridge`](../glass-bridge) app can forward notifications and location
fixes without needing the Glass to be on WiFi.

## Features

- **Notification display:** Shows incoming notifications fullscreen with app name, title, and body. Wakes screen for 8 seconds per notification.
- **History view:** Tap to toggle — last 50 notifications with timestamps.
- **Mock GPS provider:** Publishes incoming location frames as a mock provider on `GPS_PROVIDER`. Other apps (e.g. glass-weather) pick up location automatically via standard `LocationManager` APIs.
- **Tilt-to-wake:** `TiltToWakeService` uses the accelerometer to detect a head-tilt-up gesture and wakes the screen.

## Setup

```bash
# Build and install
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk

# Enable mock locations (one-time)
adb shell settings put secure mock_location 1
```

Pair Glass with the phone once via Android Bluetooth settings. The Glass
status screen shows the BT adapter name and the most recently linked peer.

## Wire protocol

Bluetooth RFCOMM, service UUID `c84c25fc-7fda-4c1d-89e6-bb5f1f9b8c3a`,
service name `GlassBridge`. Each frame is a 4-byte big-endian length prefix
followed by UTF-8 JSON. JSON is tagged with a `type` field; today's kinds:

- `{"type":"notify","app":..,"title":..,"text":..,"time":..}`
- `{"type":"location","lat":..,"lon":..,"alt":..,"acc":..,"time":..}`

The same shape lives in `Wire.java` on both sides. Adding a new message kind
means picking a new `type` value — the discriminator keeps the channel
forward-compatible.

## Architecture

- `GlassBtServer` — RFCOMM server. Accepts one connection at a time, reads framed JSON, dispatches by `type`.
- `MockGPS` — registers an Android test provider on `GPS_PROVIDER`, publishes locations received over BT.
- `TiltToWakeService` — standalone service with accelerometer listener, wakes screen via WakeLock.
- `NotifyActivity` — main UI, implements `GlassBtServer.Listener`.

## Migrating from the HTTP version

The previous `glass-notify` listened on TCP/9876. Senders that posted to
`http://<glass-ip>:9876/notify` should now POST to the **phone**'s
`http://<phone-ip>:9876/notify` — the bridge keeps the same HTTP API and
forwards each request over BT to Glass, so existing clients only need a host
change.
