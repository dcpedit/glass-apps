# LiveCard Investigation

Investigation log for getting a **native LiveCard** to appear on the Glass XE24 timeline from glass-notify (a non-system-signed third-party app). Goal: surpass GlassCompanion v3, which appears to use only SYSTEM_ALERT_WINDOW overlays — not actual timeline integration.

## Context

- **Device**: Glass XE24 stock firmware (Android 4.4.4, API 19, build XRH35 / 5585826), release-keys, rooted bootloader preserved.
- **App**: `com.glassnotify`, minSdk 19, targetSdk 22, no AndroidX, GDK extracted from `/system/framework/glass-core.jar` and used as `compileOnly` stub.
- **Current state**: `LiveCard.publish()` returns `isPublished=true` from both Activity and Service contexts, with both `REVEAL` and `SILENT` modes. Card never renders on the timeline. `com.google.glass.home` (PID 784) produces no log lines indicating it received our card.
- **System whitelist (separate problem, already proven dead)**: `com.google.android.glass.systemui` (PID 709) blocks `NotificationManager.notify()` with `skipping since notification not whitelisted` for any non-whitelisted package.

## Hypothesis ranking

| # | Hypothesis | Initial confidence |
|---|---|---|
| 1 | Missing voice trigger / Glassware declaration in manifest | ~40% |
| 2 | Missing `LiveCard.setAction(PendingIntent)` + `setVoiceActionEnabled(true)` | ~20% |
| 3 | GlassHome whitelist or signature check (requires decompile) | ~20% |
| 4 | Other manifest meta-data (`MenuItemSelected`, etc.) | ~15% |
| 5 | Fundamentally blocked for non-system apps | ~5% |

## Investigation plan

Sequential, lowest-cost-first. Stop when a step succeeds.

### Step 1 — Voice trigger manifest declaration
**Status**: completed (necessary but not sufficient — kept in place)
**Time budget**: 5-15 min
**Theory**: Original Glassware had to declare `com.google.android.glass.action.VOICE_TRIGGER` with a `VoiceTrigger` meta-data resource. Glass home likely maintains an internal registry via this mechanism; non-registered apps may be filtered from the timeline regardless of `LiveCard.publish()` success.

**Actions**:
1. Add `<intent-filter><action android:name="com.google.android.glass.action.VOICE_TRIGGER" /></intent-filter>` to the app's launcher activity (or a stub activity).
2. Create `res/xml/voice_trigger_start.xml` with a unique keyword.
3. Add `<meta-data android:name="com.google.android.glass.VoiceTrigger" android:resource="@xml/voice_trigger_start" />`.
4. Rebuild, install, restart glass-notify.
5. Trigger the CardPublisherService and verify LiveCard renders.

**Success criterion**: A test LiveCard appears on the Glass timeline (visible by swiping forward from the clock).

### Step 2 — PendingIntent action + SILENT mode + voice action enable
**Status**: ✅ COMPLETED — SUCCESS. Native LiveCard confirmed visible on timeline.
**Time budget**: 20 min
**Theory (refined after Step 1 findings)**: The only registered card in the timeline service dump (`settings_cover_live_card`) shows `"has intent"` (uses `setAction`) and `"no non-silent"` (was published with `PublishMode.SILENT`). REVEAL mode appears to be ephemeral — it animates and may not place the card persistently. The NPE in the timeline dump suggests our card client is in malformed state, possibly because it lacks the required `setAction`.

**Actions**:
1. In `CardPublisherService`, before `publish()`:
   - `card.setAction(pendingIntent)` pointing to NotifyActivity.
   - `card.setVoiceActionEnabled(true)`.
2. Change `publish(PublishMode.REVEAL)` → `publish(PublishMode.SILENT)`.
3. Rebuild, install, test.

**Success criterion**: Card appears on timeline (swipe forward/backward from clock) AND `dumpsys timeline` shows our card as a registered Client.

### Step 3 — Decompile GlassHome.apk
**Status**: not needed (Step 2 succeeded). Kept here for historical interest only.
**Time budget**: 45 min
**Theory**: There's a specific filter — by signature, package, or some other attribute — that we can identify only by reading the code. Discovering this either yields a workaround or confirms it's a dead end.

**Actions**:
1. `adb pull /system/priv-app/GlassHome.apk /tmp/glasshome/`
2. Install `apktool` (if not already), decompile.
3. `grep -r` for: `LiveCard`, `TimelineHostManager`, `signature`, `whitelist`, package allowlist patterns.
4. Look for the code path that receives notifications from `ITimelineManager` and decides what to render.
5. Document findings.

**Success criterion**: A concrete answer to "what makes Glass home render or drop a LiveCard."

### Step 4 — Other manifest tricks (conditional)
**Status**: not needed (Step 2 succeeded).
**Time budget**: 30 min
**Theory**: Based on findings from step 3, additional manifest declarations may be needed (`MenuItemSelected`, `LiveCardMenuOptions`, etc.).

### Fallback — SYSTEM_ALERT_WINDOW overlay
**Status**: not needed (Step 2 succeeded).
**Time budget**: 30 min
**Theory**: If native LiveCards are signature-locked, switch to overlay rendering (Option E). This is the approach GlassCompanion almost certainly uses. Result: card-styled overlay drawn on top of whatever's on screen, auto-dismisses after timer. Visually identical to a LiveCard from the user's perspective, but not on the actual timeline.

## Findings log

(Updated as each step completes — newest at top.)

---

### 2026-05-12 — Step 2 complete: ✅ NATIVE LIVECARD WORKING ON STOCK XE24

User confirmed seeing the card on the timeline (left of the clock, in the "past" area). The card appears alongside other native Glass timeline cards.

**The recipe that works** (all three needed together):

1. **Voice trigger declaration** (from Step 1) — registers the app as a recognized Glassware. Glass home filters out LiveCards from non-registered packages.
   - Manifest: `<intent-filter><action android:name="com.google.android.glass.action.VOICE_TRIGGER" /></intent-filter>` on the launcher Activity.
   - Manifest: `<meta-data android:name="com.google.android.glass.VoiceTrigger" android:resource="@xml/voice_trigger" />` on the same Activity.
   - `res/xml/voice_trigger.xml`: `<trigger keyword="show notifications" />`.
   - Permission: `com.google.android.glass.permission.DEVELOPMENT`.

2. **PendingIntent action** on the LiveCard — `setAction(pi)` with a PendingIntent. Without it the timeline service shows the card as malformed (NullPointerException on dump).

3. **Publish in SILENT mode** — `LiveCard.PublishMode.SILENT`. REVEAL mode is ephemeral (animation, then drop). SILENT is what the working Settings cover card uses.

Also called `setVoiceActionEnabled(true)` but its specific contribution to success is not yet isolated.

**Side benefit**: voice command "show notifications" now appears in the "ok glass" menu, confirming the Glassware registration is fully wired.

**`dumpsys timeline` output for the working card**:
```
step2-test [13122]
    - valid
    - has intent
    - has views
    - no direct rendering
    - no non-silent
```

Steps 3 and 4 and the overlay fallback are no longer needed.

### 2026-05-12 — Step 1 complete: voice trigger registered, card still ephemeral
- Added `com.google.android.glass.action.VOICE_TRIGGER` intent-filter to NotifyActivity, `res/xml/voice_trigger.xml` with keyword "show notifications", `com.google.android.glass.VoiceTrigger` meta-data, `DEVELOPMENT` permission.
- Confirmed via `dumpsys package com.glassnotify`: `com.google.android.glass.action.VOICE_TRIGGER` is registered to `com.glassnotify/.NotifyActivity`.
- Published LiveCard via `CardPublisherService`. User report: **"I see a card, but it looks like an overlay"** — visible briefly via REVEAL animation, swipe-down dismissed it, **no cards persisted on the timeline** in either direction.
- `dumpsys timeline` shows only `settings_cover_live_card [771]` as a registered Client. Our published card is not in the list.
- Dump crashes with NPE at `Client.dump(Client.java:155)` — suggests our client registration is malformed.
- Registered Settings card properties: `valid`, `has intent`, `no views`, `has direct rendering`, `no non-silent`. Key takeaways: (1) it has a PendingIntent via `setAction`, (2) it was published in SILENT mode.
- Voice trigger declaration kept in place — likely necessary for full Glassware recognition, just not sufficient on its own.

### 2026-05-12 — Investigation started
Initial state recorded. Glass-notify built with GDK from `glass-core.jar`, CardPublisherService scaffolded, LiveCard publish confirmed at the `isPublished=true` level but invisible on Glass home. Beginning Step 1.
