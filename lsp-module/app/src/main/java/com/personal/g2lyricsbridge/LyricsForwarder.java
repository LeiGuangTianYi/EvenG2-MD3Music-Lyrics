package com.personal.g2lyricsbridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * Pushes a parsed lyric timeline to whichever process of the app owns
 * {@code 127.0.0.1:21771}.
 *
 * <p>Kugou spreads one playback session over three processes (UI, {@code .message} for the lyric
 * model, {@code .support} for the MediaSession). Only one of them can bind the bridge port, so
 * every process that parses lyrics also publishes them to the port owner over loopback. When the
 * current process happens to be the owner the call lands on itself, which is harmless.
 */
final class LyricsForwarder {

    private static final String ENDPOINT = "http://127.0.0.1:21771/v1/lyrics-forward";

    private LyricsForwarder() {
    }

    static void publish(List<LyricMapParser.Line> lines, String detail) {
        if (lines == null || lines.isEmpty()) return;
        final String body;
        try {
            JSONObject root = new JSONObject();
            root.put("detail", detail == null ? "" : detail);
            JSONArray array = new JSONArray();
            for (LyricMapParser.Line line : lines) {
                JSONObject item = new JSONObject();
                item.put("b", line.begin);
                item.put("e", line.end);
                item.put("t", line.text);
                array.put(item);
            }
            root.put("lines", array);
            body = root.toString();
        } catch (Throwable error) {
            return;
        }

        Thread thread = new Thread(new Runnable() {
            @Override public void run() {
                HttpURLConnection connection = null;
                try {
                    connection = (HttpURLConnection) new URL(ENDPOINT).openConnection();
                    connection.setConnectTimeout(700);
                    connection.setReadTimeout(700);
                    connection.setRequestMethod("POST");
                    connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "application/json");
                    OutputStream out = connection.getOutputStream();
                    out.write(body.getBytes("UTF-8"));
                    out.flush();
                    out.close();
                    connection.getResponseCode();
                } catch (Throwable ignored) {
                    // No listener yet (or this is the owner and the socket is busy): next song retries.
                } finally {
                    if (connection != null) connection.disconnect();
                }
            }
        }, "G2LyricsPublish");
        thread.setDaemon(true);
        thread.start();
    }

    /** Parses the payload back on the owner side. */
    static List<LyricMapParser.Line> parse(JSONObject root) {
        List<LyricMapParser.Line> out = new ArrayList<>();
        JSONArray array = root.optJSONArray("lines");
        if (array == null) return out;
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) continue;
            String text = item.optString("t", "");
            if (text.isEmpty()) continue;
            out.add(new LyricMapParser.Line(item.optLong("b", 0L), item.optLong("e", 1L), text));
        }
        return out;
    }
}