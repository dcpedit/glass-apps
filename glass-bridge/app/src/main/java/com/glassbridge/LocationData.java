package com.glassbridge;

import org.json.JSONException;
import org.json.JSONObject;

public class LocationData {
    public final double lat;
    public final double lon;
    public final double alt;
    public final float accuracy;
    public final long time;

    public LocationData(double lat, double lon, double alt, float accuracy, long time) {
        this.lat = lat;
        this.lon = lon;
        this.alt = alt;
        this.accuracy = accuracy;
        this.time = time;
    }

    public String toJson() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", Wire.TYPE_LOCATION);
            obj.put("lat", lat);
            obj.put("lon", lon);
            obj.put("alt", alt);
            obj.put("acc", accuracy);
            obj.put("time", time);
            return obj.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }
}
