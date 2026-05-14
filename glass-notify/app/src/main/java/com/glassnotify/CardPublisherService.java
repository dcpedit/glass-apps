package com.glassnotify;

import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import android.widget.RemoteViews;

import com.google.android.glass.media.Sounds;
import com.google.android.glass.timeline.LiveCard;
import com.google.android.glass.widget.CardBuilder;

import java.util.LinkedHashMap;
import java.util.Map;

public class CardPublisherService extends Service {

    private static final String TAG = "GlassNotify";
    private static final int MAX_CARDS = 50;

    public static final String ACTION_PUBLISH = "com.glassnotify.action.PUBLISH";
    public static final String ACTION_UNPUBLISH = "com.glassnotify.action.UNPUBLISH";
    public static final String ACTION_UNPUBLISH_ALL = "com.glassnotify.action.UNPUBLISH_ALL";

    public static final String EXTRA_TAG = "tag";
    public static final String EXTRA_BODY = "body";
    public static final String EXTRA_FOOTNOTE = "footnote";
    public static final String EXTRA_TIMESTAMP = "timestamp";
    public static final String EXTRA_OPEN_APP = "open_app";
    public static final String EXTRA_OPEN_TITLE = "open_title";
    public static final String EXTRA_OPEN_TEXT = "open_text";
    public static final String EXTRA_OPEN_TIME = "open_time";

    private final LinkedHashMap<String, LiveCard> cards =
            new LinkedHashMap<String, LiveCard>(16, 0.75f, false);

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_STICKY;

        String action = intent.getAction();
        if (ACTION_UNPUBLISH.equals(action)) {
            unpublishTag(intent.getStringExtra(EXTRA_TAG));
            return START_STICKY;
        }
        if (ACTION_UNPUBLISH_ALL.equals(action)) {
            unpublishAll();
            return START_STICKY;
        }

        publish(intent);
        return START_STICKY;
    }

    private void unpublishAll() {
        int total = cards.size();
        for (LiveCard card : cards.values()) {
            try {
                if (card.isPublished()) card.unpublish();
            } catch (Throwable t) {
                Log.w(TAG, "CardPublisherService: unpublishAll skip failed card", t);
            }
        }
        cards.clear();
        Log.i(TAG, "CardPublisherService: unpublished all (" + total + ")");
    }

    private void publish(Intent intent) {
        String tag = intent.getStringExtra(EXTRA_TAG);
        String body = intent.getStringExtra(EXTRA_BODY);
        String footnote = intent.getStringExtra(EXTRA_FOOTNOTE);
        String timestamp = intent.getStringExtra(EXTRA_TIMESTAMP);

        if (tag == null) return;

        try {
            CardBuilder cb = new CardBuilder(this, CardBuilder.Layout.TEXT);
            if (body != null) cb.setText(body);
            if (footnote != null) cb.setFootnote(footnote);
            if (timestamp != null) cb.setTimestamp(timestamp);

            RemoteViews views = cb.getRemoteViews();
            LiveCard card = new LiveCard(this, tag);
            card.setViews(views);

            Intent openIntent = new Intent(this, NotifyActivity.class);
            openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            openIntent.putExtra(NotifyActivity.EXTRA_APP, intent.getStringExtra(EXTRA_OPEN_APP));
            openIntent.putExtra(NotifyActivity.EXTRA_TITLE, intent.getStringExtra(EXTRA_OPEN_TITLE));
            openIntent.putExtra(NotifyActivity.EXTRA_TEXT, intent.getStringExtra(EXTRA_OPEN_TEXT));
            openIntent.putExtra(NotifyActivity.EXTRA_TIME,
                    intent.getLongExtra(EXTRA_OPEN_TIME, 0));
            openIntent.putExtra(NotifyActivity.EXTRA_CARD_TAG, tag);

            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                piFlags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getActivity(this, tag.hashCode(), openIntent, piFlags);
            card.setAction(pi);
            card.setVoiceActionEnabled(true);

            card.publish(LiveCard.PublishMode.REVEAL);
            cards.put(tag, card);
            playNotificationChime();

            Log.i(TAG, "CardPublisherService: published " + tag
                    + " isPublished=" + card.isPublished()
                    + " total=" + cards.size());

            while (cards.size() > MAX_CARDS) {
                Map.Entry<String, LiveCard> oldest = cards.entrySet().iterator().next();
                LiveCard old = oldest.getValue();
                if (old.isPublished()) {
                    try { old.unpublish(); } catch (Throwable ignored) {}
                }
                cards.remove(oldest.getKey());
            }
        } catch (Throwable t) {
            Log.w(TAG, "CardPublisherService: publish failed for " + tag, t);
        }
    }

    private void playNotificationChime() {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am != null) am.playSoundEffect(Sounds.SUCCESS);
        } catch (Throwable t) {
            Log.w(TAG, "playNotificationChime failed: " + t.getMessage());
        }
    }

    private void unpublishTag(String tag) {
        if (tag == null) return;
        LiveCard card = cards.remove(tag);
        if (card == null) {
            Log.d(TAG, "CardPublisherService: unpublish — no card for " + tag);
            return;
        }
        try {
            if (card.isPublished()) card.unpublish();
            Log.i(TAG, "CardPublisherService: unpublished " + tag + " remaining=" + cards.size());
        } catch (Throwable t) {
            Log.w(TAG, "CardPublisherService: unpublish failed for " + tag, t);
        }
    }

    @Override
    public void onDestroy() {
        for (LiveCard c : cards.values()) {
            try { if (c.isPublished()) c.unpublish(); } catch (Throwable ignored) {}
        }
        cards.clear();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
