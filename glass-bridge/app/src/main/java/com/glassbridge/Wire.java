package com.glassbridge;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.UUID;

/**
 * Wire protocol shared with the Glass-side server.
 *
 * Frame: 4-byte big-endian length, then UTF-8 JSON bytes.
 * JSON shape: { "type": "<kind>", ... }
 *
 * Kinds today:
 *   notify   { app, title, text, time }
 *   location { lat, lon, alt, acc, time }
 *   time     { millis, tz }
 *   wifi     { enabled }
 *
 * Future: chat, etc. The "type" discriminator keeps the channel forward-compatible.
 *
 * The same UUID and framing must exist on the Glass side. If you change either,
 * change it in both apps.
 */
public final class Wire {

    public static final UUID SERVICE_UUID =
            UUID.fromString("c84c25fc-7fda-4c1d-89e6-bb5f1f9b8c3a");
    public static final String SERVICE_NAME = "GlassBridge";

    public static final String TYPE_NOTIFY = "notify";
    public static final String TYPE_LOCATION = "location";
    public static final String TYPE_TIME = "time";
    public static final String TYPE_WIFI = "wifi";

    public static final int MAX_FRAME_BYTES = 65536;
    public static final Charset UTF8 = Charset.forName("UTF-8");

    private Wire() {}

    public static void writeFrame(DataOutputStream out, String json) throws IOException {
        byte[] body = json.getBytes(UTF8);
        if (body.length > MAX_FRAME_BYTES) {
            throw new IOException("frame too large: " + body.length);
        }
        out.writeInt(body.length);
        out.write(body);
        out.flush();
    }

    /** Reads one framed JSON message. Returns null at clean EOF. */
    public static String readFrame(DataInputStream in) throws IOException {
        int len;
        try {
            len = in.readInt();
        } catch (EOFException e) {
            return null;
        }
        if (len < 0 || len > MAX_FRAME_BYTES) {
            throw new IOException("invalid frame length: " + len);
        }
        byte[] buf = new byte[len];
        in.readFully(buf);
        return new String(buf, UTF8);
    }
}
