# glass-bridge / glass-notify BT migration checklist

UUID: `c84c25fc-7fda-4c1d-89e6-bb5f1f9b8c3a`
Service name: `GlassBridge`
Wire format: 4-byte big-endian length + UTF-8 JSON; messages tagged with `type` field.

## glass-bridge (new phone app)

### Project scaffolding
- [x] Directory layout (`app/src/main/{java,res}`)
- [x] `settings.gradle`
- [x] `build.gradle` (root, AGP 8.9.0, no AndroidX)
- [x] `gradle.properties`
- [x] `app/build.gradle` (minSdk 24, targetSdk 34, namespace `com.glassbridge`)
- [x] Gradle wrapper (jar, properties, gradlew) — copied from glass-notify-client
- [x] `res/values/strings.xml`
- [x] `res/values/styles.xml`
- [x] `res/drawable/ic_launcher.xml` — copied
- [x] `AndroidManifest.xml` — BT perms (legacy + 12+), foreground service types, autostart receiver, notification listener service

### Shared wire protocol
- [x] `Wire.java` — UUID, 4-byte length + JSON framing, `TYPE_NOTIFY` / `TYPE_LOCATION`, 64KB max frame, `readFrame` / `writeFrame` helpers

### Data + prefs
- [x] `NotificationData.java` — adds `"type":"notify"` to JSON
- [x] `LocationData.java` — adds `"type":"location"`
- [x] `Prefs.java` — Glass MAC / name, bridge-active flag, GPS interval

### BT link
- [x] `BridgeService.java` — foreground service, persistent RFCOMM, queue, exponential reconnect (1s -> 30s), state broadcasts, FGS types, `enqueue` / `start` / `stop` / `reconnect` static helpers

### HTTP ingress
- [x] `HttpServer.java` — port 9876, `/notify` and `/location`, schema-compatible with old glass-notify HTTP API; forwards to `BridgeService.enqueue`
- [x] HTTP server lifecycled inside `BridgeService.onCreate` / `onDestroy`

### Phone-side captures
- [x] `NotificationCaptureService.java` — same filtering as old client; sends through bridge
- [x] `LocationAlarmReceiver.java` — periodic GPS via bridge

### Autostart
- [x] `BootReceiver.java` — `BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` / `MY_PACKAGE_REPLACED`, restarts bridge if it was active and reschedules GPS alarm
- [x] Receiver registered in manifest

### UI
- [x] `activity_main.xml` — device picker row, Start/Stop link button, BT settings shortcut, phone IP display, GPS interval, Test button, status label, activity log
- [x] `MainActivity.java`
  - [x] Bonded-device picker dialog
  - [x] Bridge start/stop button wiring
  - [x] GPS start/stop button wiring
  - [x] Test button -> `BridgeService.enqueue(test JSON)`
  - [x] Live status from `BridgeService.ACTION_STATUS` broadcasts
  - [x] Phone LAN IP display
  - [x] BT settings shortcut intent
  - [x] Notification-listener-access prompt
  - [x] Permission requests (`POST_NOTIFICATIONS`, `ACCESS_FINE_LOCATION`, `BLUETOOTH_CONNECT`)
  - [x] Activity log

## glass-notify (modify in place)

- [x] `Wire.java` duplicated into `com.glassnotify` (Glass targets API 22 — keep self-contained, no AndroidX)
- [x] `GlassBtServer.java` — `BluetoothServerSocket.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID)`, accept loop, per-connection reader, dispatch by `type` to existing `Listener`
- [x] `NotifyActivity.java` — swap `GlassHttpServer` -> `GlassBtServer`; status screen now shows BT adapter name + linked peer instead of WiFi IP
- [x] `AndroidManifest.xml` — added `BLUETOOTH` / `BLUETOOTH_ADMIN`, dropped `INTERNET` / `ACCESS_WIFI_STATE` / `usesCleartextTraffic`
- [x] `GlassHttpServer.java` deleted

## Cross-cutting

- [x] glass-bridge `README.md`
- [x] glass-notify `README.md` updated for BT
- [x] Build both modules (`./gradlew assembleDebug` x 2) — both BUILD SUCCESSFUL
- [x] Manual smoke test plan documented (see below)

## Manual smoke test plan

1. **Pair.** On the phone, Settings -> Bluetooth -> pair "Glass".
2. **Install both APKs.**
   ```sh
   (cd glass-notify && ./gradlew assembleDebug && \
      adb -s <glass-serial> install -r app/build/outputs/apk/debug/app-debug.apk)
   (cd glass-bridge && ./gradlew assembleDebug && \
      adb -s <phone-serial> install -r app/build/outputs/apk/debug/app-debug.apk)
   ```
3. **Open glass-notify on Glass.** Status screen should read `BT: Glass` (or
   the device's adapter name) and `Listening...`.
4. **Open Glass Bridge on the phone.** Grant the BT/location/notification
   prompts. Tap **Choose...** -> pick the Glass row. Tap **Start link**. The
   status line should walk through `Connecting...` -> `Connected`.
5. **Glass status screen** should now show `Linked: <phone name>`.
6. **Tap "Send Test Notification"** in the bridge. Glass should display the
   test notification within ~1 second and wake the screen.
7. **HTTP path:** from any LAN host, `curl -X POST
   http://<phone-ip>:9876/notify -H 'Content-Type: application/json' -d
   '{"app":"curl","title":"hi","text":"from LAN"}'` — the notification should
   appear on Glass.
8. **GPS path:** in the bridge tap **Start GPS** (interval = 1 min for
   testing). Within ~1 min Glass status should show `GPS` in extras and the
   mock location provider on Glass should be advancing.
9. **Reconnect:** turn the phone's BT off and back on; the bridge status
   should drop to `Disconnected` then return to `Connected` automatically.
10. **Persistence:** reboot the phone. After unlock the bridge should
    auto-restart (foreground notification reappears) and Glass relinks
    without opening the bridge UI.

## Out of scope this pass

- BT PAN tethering for glass-weather internet
- AI chat plumbing (protocol slot reserved via `type` field)
- Auth / tokens on the HTTP side
- Removing `glass-notify-client` (leave for now)
