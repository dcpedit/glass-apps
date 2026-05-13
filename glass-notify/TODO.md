# glass-notify — Native LiveCards

Notes on how the current native-LiveCard implementation got there, plus what's
been resolved and what's still open.

## What it took to get native LiveCards working

The full investigation log is in [LIVECARD_INVESTIGATION.md](LIVECARD_INVESTIGATION.md). Short version of the changes that made the difference:

### 1. Extract the GDK from Glass itself

The Glass GDK isn't on Maven; the only copy is inside the Glass system framework.

```bash
adb pull /system/framework/glass-core.jar
d2j-dex2jar glass-core.jar -o gdk-stub.jar
```

Drop the resulting jar at `app/libs/gdk-stub.jar` and add to `app/build.gradle`:

```gradle
dependencies {
    compileOnly files('libs/gdk-stub.jar')
}
```

`compileOnly` because the runtime is provided by Glass — bundling these classes into the APK would double-class them at install time.

### 2. Register the app as a recognized Glassware

The Glass home process filters out LiveCards from packages that aren't registered as Glassware via the voice-trigger mechanism. `LiveCard.publish()` returns `isPublished=true` regardless, but home silently drops the card at render time.

Manifest additions on the launcher activity:

```xml
<intent-filter>
    <action android:name="com.google.android.glass.action.VOICE_TRIGGER" />
</intent-filter>
<meta-data
    android:name="com.google.android.glass.VoiceTrigger"
    android:resource="@xml/voice_trigger" />
```

Plus `res/xml/voice_trigger.xml`:

```xml
<trigger keyword="show notifications" />
```

And the permission:

```xml
<uses-permission android:name="com.google.android.glass.permission.DEVELOPMENT" />
```

Confirmation that it took: `"show notifications"` appears in the **ok glass** menu and `dumpsys package com.glassnotify` lists the `VOICE_TRIGGER` action.

### 3. Publish LiveCards from a Service, not an Activity

LiveCards from Activity context publish but get cleaned up when the Activity backgrounds. [CardPublisherService](app/src/main/java/com/glassnotify/CardPublisherService.java) — declared `<service android:name=".CardPublisherService" />` in the manifest — holds the `LiveCard` references for the process lifetime.

The service accepts two actions:

- `ACTION_PUBLISH` (default): build a `CardBuilder.Layout.TEXT` card from the intent extras, attach the open `PendingIntent`, and call `publish(REVEAL)`.
- `ACTION_UNPUBLISH`: look up the card by tag and call `unpublish()`. NotifyActivity fires this after the user taps a card and opens it in detail mode, so the timeline entry disappears once it's been read.

`START_STICKY` ensures the service survives restart pressure. The newest 50 cards are tracked; older ones are evicted with `unpublish()` when the cap is hit.

### 4. The right LiveCard call

```java
LiveCard card = new LiveCard(this, tag);
card.setViews(cardBuilder.getRemoteViews());
card.setAction(pendingIntent);          // without this: dumpsys shows NullPointerException
card.setVoiceActionEnabled(true);       // makes the card "complete" for home's filter
card.publish(LiveCard.PublishMode.REVEAL);
audioManager.playSoundEffect(Sounds.SUCCESS);   // standard Glass notification ding
```

`REVEAL` plays the timeline reveal animation (zoom out, drop the card in, zoom back) and persists the card. Initial testing concluded `REVEAL` was ephemeral and we shipped with `SILENT`; that was wrong — REVEAL was being torn down by Glass home's unregistered-Glassware filter, not by `REVEAL` itself. Once step 2 (voice trigger) and the priv-app deployment (§ priv-app below) were in place, REVEAL persists correctly. The chime is a separate concern — REVEAL handles only the visual.

Diagnostic to confirm: `adb shell dumpsys timeline` should list the card under `Clients` with `valid / has intent / has views`. That status mirrors the system's own `settings_cover_live_card` — the proof it's a real registered timeline client.

### 5. Run the BT acceptor as its own foreground service

The first version owned the RFCOMM server inside `NotifyActivity`. The activity stopped existing the moment the user swiped back to the timeline, taking the BT acceptor with it — the phone bridge could never reconnect, and notifications backed up on the phone until someone re-opened glass-notify.

[BtServerService](app/src/main/java/com/glassnotify/BtServerService.java) now owns the persistent BT link, `MockGPS`, the notification history (`/data/data/com.glassnotify/files/history.json`), the time-sync handler (`AlarmManager.setTime/setTimeZone`), and the timeline-card dispatch. It runs as a foreground service (`startForeground` with a `PRIORITY_MIN` notification) so Android keeps the process alive. A [BootReceiver](app/src/main/java/com/glassnotify/BootReceiver.java) starts the service on `BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` so the link comes up without anyone opening the app.

`NotifyActivity` is now a thin viewer: it reads the history via `BtServerService.snapshotHistory()` and subscribes to `ACTION_HISTORY_CHANGED` / `ACTION_STATUS_CHANGED` broadcasts for live updates. Mutations (`markIndexRead`, `clearAllHistory`) route through static accessors on the service. The activity's `onDestroy` no longer stops the link.

Diagnostic to confirm: after a reboot, `dumpsys activity services com.glassnotify` should show `BtServerService` running as `isForeground=true` even with NotifyActivity not in focus, and `dumpsys timeline` should be receiving cards while the user is on `MainTimelineActivity`.

### 6. Priv-app deployment for `SET_TIME`

Stock XE24 ships with a clock that drifts off without WiFi or MyGlass syncing. Setting the system clock requires `android.permission.SET_TIME`, which is `signatureOrSystem` — apps installed via `adb install` can't get it.

Path: `fastboot oem unlock` to unlock the bootloader, then flash Google's official XE24 rooted boot.img (SHA1 `4e582d8db3cf2f21c3e74a73f76cb5796a2ac4d9` from [the Glass downloads page](https://developers.google.com/glass/tools-downloads/system)). The rooted boot.img sets `ro.secure=0`/`ro.debuggable=1`, which makes `adbd` run as root and lets us `mount -o remount,rw /system`. Push the APK to `/system/priv-app/GlassNotify.apk` (`chmod 644`, `chown root:root`) and reboot — `dumpsys package com.glassnotify` then shows `flags=[... PRIVILEGED ]` with `SET_TIME` and `SET_TIME_ZONE` in `grantedPermissions`. On KitKat the priv-app whitelist XML mechanism doesn't exist; placement in `/system/priv-app/` alone is enough.

The Wire protocol carries a `time` message (`{millis, tz}`) from the phone bridge. `BridgeService` sends one frame on each BT connect and then every 60min while linked. `BtServerService.onTimeReceived` calls `AlarmManager.setTime(millis)` + `setTimeZone(tz)`. Cover-card clock flipped from `6:17 GMT` to `2:18 EDT` within seconds of the first push after the priv-app deploy.

Caveat: uninstall any user-side `com.glassnotify` before pushing to `/system/priv-app/`, or the user-version shadows the priv-app version.

---

## Resolved log

### LiveCard architecture (2026-05-12 → 2026-05-13)

- **Detail Activity on tap.** `CardPublisherService` now carries `EXTRA_OPEN_APP/TITLE/TEXT/TIME` and the card's tag through the `PendingIntent`. `NotifyActivity` reuses its detail-mode layout via `enterDetailModeImmediate(NotificationData)` so cold-launch from a card tap drops straight into the full-body scrollable view with the ✕ close affordance.
- **Card lifecycle on tap.** Opening a notification fires `CardPublisherService.ACTION_UNPUBLISH` with the card's tag; `dumpsys timeline` confirms the entry disappears immediately. Pure swipe-down dismiss is still not addressed (see open items).
- **Card icon — not feasible.** `CardBuilder.setIcon` throws `IllegalStateException: CardBuilder.Layout.TEXT does not support the "icon" attribute`. Icon support requires `Layout.AUTHOR`, `Layout.COLUMNS`, `Layout.MENU`, or `Layout.ALERT` — each changes the visual structure of the card body. Out of scope for a polish item; revisit if/when we redesign the card layout.
- **Notification chime + REVEAL.** Switched `publish` from `SILENT` to `REVEAL` (works now that the home filter is satisfied) and added `AudioManager.playSoundEffect(Sounds.SUCCESS)` right after publish. New notifications fire the standard Glass reveal animation **and** the standard ding.
- **Detail scroll.** Replaced a synthetic-MotionEvent dispatch with direct `bodyScroll.scrollTo(0, …)` in `handleDetailTouch`. Forward swipe (positive X delta) maps to `scrollY` growing — content scrolls up, more body revealed. Clamped to `[0, max(child.height − viewport.height, 0)]`.
- **Single-swipe back to timeline.** Detail mode entered via a card tap (`detailFromCardTap = true`) now exits directly via `moveTaskToBack(true)` instead of landing on a summary intermediate. Also: new notifications no longer yank the user out of detail mode mid-read.

### Glass-side architectural refactor (2026-05-13)

- **BT link survives swiping away from the activity.** Moved BT ownership from `NotifyActivity` into [BtServerService](app/src/main/java/com/glassnotify/BtServerService.java) (foreground service). Added [BootReceiver](app/src/main/java/com/glassnotify/BootReceiver.java) for auto-start on boot / package replace. Verified: glass-notify cards arrive on the timeline while the user is on `MainTimelineActivity`, no glass-notify Activity in focus.

### Phone-side bridge

- **Notification queue cap.** `BridgeService.enqueue` queues across BT dropouts as designed; queue is capped at 50 with newest-wins eviction so an unattended overnight outage can't produce a 500-card flood on reconnect.
- **Battery whitelist UX.** New `Battery` button in the bridge UI fires `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` when not Doze-whitelisted, else deep-links to `ACTION_APPLICATION_DETAILS_SETTINGS` so the user can flip OnePlus's "Allow background activity" toggle. One-time onResume dialog nudges the user the first time the app opens without the Doze exemption.

  *Root cause documented in [glass-bridge/README.md](../glass-bridge/README.md):* OnePlus's `OplusHansManager` aggressively freezes background apps. While BT is up the bridge is protected (`importance=bt`), but the moment the link drops the governor freezes the process and the writer can't recover until something wakes the app. Whitelisting via both **Settings → Apps → Glass Bridge → Battery → Allow background activity** and **Settings → Battery → Advanced → Optimize battery use → Glass Bridge → Don't optimize** removes the freeze.

### Clock sync (2026-05-12)

See § 6 above for the full priv-app deploy + Wire `time` frame story.

### Dead code cleanup (2026-05-12)

Removed `postSystemNotification`, `ensureNotificationChannel`, `SYSTEM_NOTIFICATION_ID`, `CHANNEL_ID`, `nm.cancelAll()`, and all stale imports from NotifyActivity. After the BtServerService refactor, the activity also no longer owns `GlassBtServer`, `MockGPS`, the history list, `wakeLock`-driven `loadHistory`/`saveHistory`/`publishTimelineCard`, or `AlarmManager` calls — those moved to BtServerService.

---

## Still open

- **Pure swipe-down dismiss detection.** When the user swipes a card down on the timeline (without opening it), Glass home dismisses the card visually but `CardPublisherService` still holds the `LiveCard` reference. The GDK has no public callback for this. The 50-card cap trims eventually; tap-to-open also unpublishes; but a true swipe-only dismiss leaks until eviction. Would need either an undocumented timeline observer or accept the leak.
