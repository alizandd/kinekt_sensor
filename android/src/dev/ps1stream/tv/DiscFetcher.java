package dev.ps1stream.tv;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Locale;

/** Reads disc metadata and raw 2352-byte sectors from api/disc.php. */
final class DiscFetcher {
    static final int SECTOR = 2352;
    private static final int ATTEMPTS = 6;

    final String baseUrl;
    final String discId;
    String title;
    long sectors;

    DiscFetcher(String baseUrl, String discId) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
        this.discId = discId;
    }

    private String endpoint(String query) throws IOException {
        return baseUrl + "api/disc.php?id=" + URLEncoder.encode(discId, "UTF-8") + "&" + query;
    }

    /** Loads the manifest and returns a single-BIN CUE sheet describing the disc. */
    String loadCue() throws Exception {
        JSONObject meta = new JSONObject(new String(get(endpoint("meta=1"), -1), "UTF-8"));
        if (meta.optInt("sectorSize") != SECTOR) throw new IOException("Unsupported sector size");
        title = meta.optString("title", discId);
        sectors = meta.getLong("sectors");
        JSONArray tracks = meta.getJSONArray("tracks");
        StringBuilder cue = new StringBuilder("FILE \"disc.bin\" BINARY\n");
        JSONObject previous = null;
        for (int i = 0; i < tracks.length(); i++) {
            JSONObject t = tracks.getJSONObject(i);
            int id = t.getInt("id");
            if (id == 0) continue; // whole-disc pseudo track used by the web player
            long begin = t.getLong("begin");
            cue.append(String.format(Locale.US, "  TRACK %02d %s\n", id, t.optBoolean("audio") ? "AUDIO" : "MODE2/2352"));
            if (previous != null && previous.getLong("end") < begin) {
                cue.append("    INDEX 00 ").append(msf(previous.getLong("end"))).append('\n');
            }
            cue.append("    INDEX 01 ").append(msf(begin)).append('\n');
            previous = t;
        }
        if (previous == null) throw new IOException("Manifest has no tracks");
        return cue.toString();
    }

    private static String msf(long lba) {
        return String.format(Locale.US, "%02d:%02d:%02d", lba / 4500, lba / 75 % 60, lba % 75);
    }

    /** Called from native code (any thread). Fills dst with count sectors starting at start. */
    @SuppressWarnings("unused")
    boolean fetch(byte[] dst, int start, int count) {
        long delay = 250;
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                byte[] data = get(endpoint("start=" + start + "&count=" + count), count * SECTOR);
                System.arraycopy(data, 0, dst, 0, data.length);
                return true;
            } catch (Exception e) {
                Log.w("PS1Disc", "sectors " + start + "+" + count + " attempt " + attempt + ": " + e);
                if (attempt == ATTEMPTS) break;
                try { Thread.sleep(delay); } catch (InterruptedException ie) { return false; }
                delay = Math.min(delay * 2, 4000);
            }
        }
        return false;
    }

    /** api/disc.php reports failures as {"error": "..."}; returns ": <message>" or "". */
    private static String serverError(HttpURLConnection c) {
        try {
            InputStream err = c.getErrorStream();
            if (err == null) return "";
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            for (int n; out.size() < 4096 && (n = err.read(buf)) > 0; ) out.write(buf, 0, n);
            err.close();
            String message = new JSONObject(out.toString("UTF-8")).optString("error");
            return message.isEmpty() ? "" : ": " + message;
        } catch (Exception e) {
            return "";
        }
    }

    /** GET a URL; when expected >= 0 the body must be exactly that many bytes. */
    private static byte[] get(String url, int expected) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        c.setUseCaches(false);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code + serverError(c));
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(expected > 0 ? expected : 4096);
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            in.close(); // fully read + closed: the connection returns to the keep-alive pool
            if (expected >= 0 && out.size() != expected) {
                throw new IOException("Short read: " + out.size() + " of " + expected);
            }
            return out.toByteArray();
        } catch (IOException e) {
            c.disconnect();
            throw e;
        }
    }
}
