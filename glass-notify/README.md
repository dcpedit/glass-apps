# glass-notify

Glass-side receiver. Listens on a Bluetooth RFCOMM service so the phone-side
[`glass-bridge`](../glass-bridge) app can forward notifications, location
fixes, and time-sync frames without needing the Glass to be on WiFi.

## Features

- **Native timeline cards.** Each incoming notification publishes a real
  `LiveCard` to the Glass home timeline via `CardPublisherService`. Glass home
  plays the reveal animation, the GDK's `Sounds.SUCCESS` chime fires alongside
  it, and the card persists until tapped or evicted by the 50-card cap.
- **Tap-to-detail.** Tapping a card opens a full-screen Activity with the
  complete title + body in a scrollable layout — forward/backward touchpad
  swipes scroll the body, tap or swipe-down returns straight to the timeline.
  Tapping a card also unpublishes it, so the timeline doesn't accumulate read
  cards.
- **Persistent BT link.** The RFCOMM acceptor lives in `BtServerService`, a
  foreground service started at boot by `BootReceiver`. The link survives the
  user swiping away from the activity, surviving reboots, and surviving
  package replaces. Notifications arrive while the user is on the home cover.
- **System-clock sync.** Phone pushes `{millis, tz}` frames on every BT
  connect + hourly while linked. Glass-notify, installed as a priv-app, has
  the `SET_TIME` / `SET_TIME_ZONE` permissions and calls
  `AlarmManager.setTime` / `setTimeZone` — fixes the cover-card clock on
  devices that can't reach MyGlass for time sync.
- **Mock GPS provider.** Publishes incoming location frames as a mock provider
  on `GPS_PROVIDER`. Other apps (e.g. glass-weather) pick up location
  automatically via standard `LocationManager` APIs.
- **Tilt-to-wake.** `TiltToWakeService` uses the accelerometer to detect a
  head-tilt-up gesture and wakes the screen.
- **History view.** The Activity is a thin viewer over `BtServerService`'s
  history list — last 50 notifications with timestamps, swipe between cards,
  tap to enter detail, swipe down to clear-all confirm.

## Setup

### Quick (no system-clock sync)

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk

# Mock location provider (one-time)
adb shell settings put secure mock_location 1
```

Pair Glass with the phone once via Android Bluetooth settings. The Glass
status screen shows the BT adapter name and the most recently linked peer.

### Full (priv-app, enables system-clock sync)

`SET_TIME` is a `signatureOrSystem` permission — granted only when the APK
lives in `/system/priv-app/`. That requires `ro.secure=0` / `ro.debuggable=1`,
which on stock XE24 requires flashing Google's official rooted boot image.

```bash
# 1. Unlock the bootloader (factory-wipes /data on some builds; KitKat XE24 leaves data intact)
adb reboot bootloader
fastboot oem unlock

# 2. Flash the XE24 rooted boot.img from https://developers.google.com/glass/tools-downloads/system
#    Verify: sha1 4e582d8db3cf2f21c3e74a73f76cb5796a2ac4d9
fastboot flash boot path/to/xe24-boot.img
fastboot reboot

# 3. Push the APK to /system/priv-app/
adb shell mount -o remount,rw /system
adb uninstall com.glassnotify       # remove any user-side install first; it shadows the priv-app
adb push app/build/outputs/apk/debug/app-debug.apk /system/priv-app/GlassNotify.apk
adb shell "chmod 644 /system/priv-app/GlassNotify.apk; chown root:root /system/priv-app/GlassNotify.apk"
adb reboot
```

After reboot, `dumpsys package com.glassnotify` should show
`flags=[... PRIVILEGED ]` with `SET_TIME` and `SET_TIME_ZONE` in
`grantedPermissions`. `BtServerService` autostarts via `BootReceiver`. Full
investigation log is in [LIVECARD_INVESTIGATION.md](LIVECARD_INVESTIGATION.md);
priv-app deployment specifics are in [TODO.md](TODO.md) § 6.

## Wire protocol

Bluetooth RFCOMM, service UUID `c84c25fc-7fda-4c1d-89e6-bb5f1f9b8c3a`,
service name `GlassBridge`. Each frame is a 4-byte big-endian length prefix
followed by UTF-8 JSON. JSON is tagged with a `type` field; today's kinds:

- `{"type":"notify","app":..,"title":..,"text":..,"time":..}` — body to render on the timeline
- `{"type":"location","lat":..,"lon":..,"alt":..,"acc":..,"time":..}` — pushed to the mock provider
- `{"type":"time","millis":..,"tz":..}` — `AlarmManager.setTime` + `setTimeZone`

The same shape lives in `Wire.java` on both sides. Adding a new kind means
picking a new `type` value — the discriminator keeps the channel
forward-compatible.

## Architecture

```
BootReceiver ──BOOT_COMPLETED / MY_PACKAGE_REPLACED──▶ BtServerService (foreground)
                                                           │
                              ┌────────────────────────────┼─────────────────────────┐
                              │                            │                         │
                          GlassBtServer                MockGPS               (publishes cards via)
                          (RFCOMM accept loop)         (LocationManager       │
                              │                         test provider)        ▼
                              ▼                                       CardPublisherService
                  onNotificationReceived ─┐                            (one LiveCard per tag,
                  onLocationReceived ─────┤                            REVEAL + Sounds.SUCCESS)
                  onTimeReceived ─────────┤                                    │
                  onRequestReceived ──────┘                                    ▼
                                                                       Glass home timeline
                              broadcasts ACTION_HISTORY_CHANGED
                              broadcasts ACTION_STATUS_CHANGED
                                            │
                                            ▼
                                     NotifyActivity (viewer)
                                     - reads BtServerService.snapshotHistory()
                                     - renders summary / detail mode
                                     - mark-read & clear-all route back through static accessors
```

Files:

- [`BtServerService`](app/src/main/java/com/glassnotify/BtServerService.java) — foreground service, owns BT + MockGPS + history + time-sync; static accessors expose state to the activity.
- [`BootReceiver`](app/src/main/java/com/glassnotify/BootReceiver.java) — auto-starts `BtServerService` on boot / package replace.
- [`CardPublisherService`](app/src/main/java/com/glassnotify/CardPublisherService.java) — `ACTION_PUBLISH` builds a `CardBuilder.Layout.TEXT` card and calls `publish(REVEAL)`; `ACTION_UNPUBLISH` removes a card by tag. Plays `Sounds.SUCCESS` after each publish.
- [`GlassBtServer`](app/src/main/java/com/glassnotify/GlassBtServer.java) — RFCOMM `listenUsingRfcommWithServiceRecord`, dispatches `type`-tagged JSON to a `Listener`.
- [`MockGPS`](app/src/main/java/com/glassnotify/MockGPS.java) — registers an Android test provider on `GPS_PROVIDER`.
- [`TiltToWakeService`](app/src/main/java/com/glassnotify/TiltToWakeService.java) — accelerometer listener, wakes the screen via `WakeLock`.
- [`NotifyActivity`](app/src/main/java/com/glassnotify/NotifyActivity.java) — viewer over `BtServerService`. No BT or data ownership; reads via `snapshotHistory()`, listens for `ACTION_HISTORY_CHANGED` / `ACTION_STATUS_CHANGED` broadcasts.

## Diagnostics

- `adb shell dumpsys activity services com.glassnotify` — confirm `BtServerService` is running with `isForeground=true`.
- `adb shell dumpsys timeline` — confirm cards are registered with `valid / has intent / has views`.
- `adb shell dumpsys package com.glassnotify | grep -E 'flags|grantedPermissions' -A5` — confirm `PRIVILEGED` flag and `SET_TIME` / `SET_TIME_ZONE` grants.
- `adb logcat | grep GlassNotify` — service startup, notification arrivals, time-sync, card publishes/unpublishes.

## Migrating from the HTTP version

The previous `glass-notify` listened on TCP/9876. Senders that posted to
`http://<glass-ip>:9876/notify` should now POST to the **phone**'s
`http://<phone-ip>:9876/notify` — the bridge keeps the same HTTP API and
forwards each request over BT to Glass, so existing clients only need a host
change.
