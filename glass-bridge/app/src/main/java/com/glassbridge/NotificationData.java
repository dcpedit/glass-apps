package com.glassbridge;

import org.json.JSONException;
import org.json.JSONObject;

public class NotificationData {
    public final String app;
    public final String title;
    public final String text;
    public final long time;

    public NotificationData(String app, String title, String text, long time) {
        this.app = app != null ? app : "";
        this.title = title != null ? title : "";
        this.text = text != null ? text : "";
        this.time = time;
    }

    public String toJson() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", Wire.TYPE_NOTIFY);
            obj.put("app", app);
            obj.put("title", title);
            obj.put("text", text);
            obj.put("time", time);
            return obj.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }
}
