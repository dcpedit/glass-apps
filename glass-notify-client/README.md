# glass-notify-client

Android phone companion app that forwards phone notifications and periodic GPS location to [glass-notify](../glass-notify/) over HTTP.

## Features

- **Notification capture:** `NotificationListenerService` captures phone notifications, filters out ongoing/group summaries, and POSTs each one to Glass as a fire-and-forget HTTP request.
- **Hourly GPS:** `AlarmManager` fires roughly once an hour, reads the phone's last-known location, and POSTs it to Glass — enough for apps like glass-weather without draining the battery.
- **Send Test Notification button:** POSTs a sample notification to the configured Glass IP. Useful for verifying connectivity without waiting for a real notification.
- **No foreground service required:** Each request is independent. The system keeps the notification listener bound; the alarm fires regardless of app state.

## Setup

1. Install on phone.
2. Launch and enter the Glass IP address (shown on glass-notify's status bar, e.g. `192.168.1.42`).
3. Tap **Start** to enable forwarding. The app will prompt for notification listener access on first start.
4. Grant location permission when prompted (used for the hourly GPS POST).
5. Tap **Send Test Notification** at any time to verify the connection.

The host field is saved across launches. While forwarding is active, the field is locked; tap **Stop** to edit.

## Permissions

- `INTERNET` — HTTP requests to Glass.
- `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION` — last-known GPS for hourly forwarding.
- `POST_NOTIFICATIONS` — Android 13+ notification UI for the app itself.
- Notification listener access — system-level grant required (the app opens settings for you).

## What is sent

The phone POSTs to two endpoints on the Glass HTTP server (port `9876`). The full schemas live in [glass-notify's README](../glass-notify/README.md), but in summary:

- `POST /notify` — `{"app","title","text","time"}` — sent for each non-ongoing, non-summary notification while forwarding is active, plus once when you tap the test button.
- `POST /location` — `{"lat","lon","alt","acc","time"}` — sent roughly once an hour while forwarding is active.

Other apps on the LAN can hit the same endpoints directly; this client is just one possible sender.

## Build

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Targets minSdk 24 (Android 7.0+), Java 11.
