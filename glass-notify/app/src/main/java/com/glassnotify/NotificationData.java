package com.glassnotify;

public class NotificationData {
    public final String app;
    public final String title;
    public final String text;
    public final long time;
    public boolean read;

    public NotificationData(String app, String title, String text, long time) {
        this.app = app != null ? app : "";
        this.title = title != null ? title : "";
        this.text = text != null ? text : "";
        this.time = time;
        this.read = false;
    }
}
