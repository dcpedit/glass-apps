package com.glassbridge;

import android.app.Notification;
import android.app.NotificationManager;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

public class NotificationCaptureService extends NotificationListenerService {

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn.getPackageName().equals(getPackageName())) return;

        // Forward whenever the bridge has been turned on, regardless of link state.
        // BridgeService queues frames until Glass reconnects.
        if (!Prefs.isBridgeActive(this)) return;

        Notification notification = sbn.getNotification();
        if (notification == null) return;

        if ((notification.flags & Notification.FLAG_ONGOING_EVENT) != 0) return;
        if ((notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
        // Apps set FLAG_LOCAL_ONLY when they explicitly don't want the notification
        // mirrored to wearables / companion devices. Honor it.
        if ((notification.flags & Notification.FLAG_LOCAL_ONLY) != 0) return;

        // Silent notifications = channel importance <= IMPORTANCE_LOW (no sound /
        // vibration / peek). That's what Android groups into the "Silent" tray and
        // is the right signal to skip mirroring.
        Ranking ranking = new Ranking();
        RankingMap rankingMap = getCurrentRanking();
        if (rankingMap != null && rankingMap.getRanking(sbn.getKey(), ranking)) {
            if (ranking.getImportance() <= NotificationManager.IMPORTANCE_LOW) return;
        }

        Bundle extras = notification.extras;
        if (extras == null) return;

        CharSequence titleCs = extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence textCs = extras.getCharSequence(Notification.EXTRA_TEXT);
        CharSequence bigTextCs = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);

        if (titleCs == null && textCs == null && bigTextCs == null) return;

        String title = titleCs != null ? titleCs.toString() : "";
        String text = textCs != null ? textCs.toString() : "";
        String bigText = bigTextCs != null ? bigTextCs.toString() : "";

        if (!bigText.isEmpty() && !bigText.equals(text)) {
            if (text.isEmpty() || bigText.startsWith(text + "\n")) {
                text = bigText;
            } else {
                text = text + "\n\n" + bigText;
            }
        }

        String appLabel;
        try {
            appLabel = getPackageManager()
                    .getApplicationLabel(
                            getPackageManager().getApplicationInfo(sbn.getPackageName(), 0))
                    .toString();
        } catch (Exception e) {
            appLabel = sbn.getPackageName();
        }

        NotificationData data = new NotificationData(appLabel, title, text, System.currentTimeMillis());
        BridgeService.enqueue(this, data.toJson());
    }
}
