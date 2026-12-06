package com.personal.g2lyricsbridge;

import android.media.MediaMetadata;
import android.media.session.PlaybackState;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Cross-process playback reporter.
 *
 * <p>Kugou splits itself in two: the UI and lyric model live in the main process, while the
 * {@code MediaSession} (and therefore title / artist / playhead) lives in
 * {@code com.kugou.android.lite:support}. The lyric bridge server can only bind
 * {@code 127.0.0.1:21771} once, so the secondary process does not start a second server — it
 * forwards every session update to the main process over loopback instead.
 */
final class PlaybackReporter {

    private static final String TAG = "G2LyricsBridge";
    private static final String ENDPOINT = "http://127.0.0.1:21771/v1/playback";

    private static volatile String title = "";
    private static volatile String artist = "";
    private static volatile long durationMs = 0L;
    private static volatile long lastPositionMs = 0L;
    private static volatile boolean lastPlaying = false;
    private static volatile double lastSpeed = 1.0d;

    private PlaybackReporter() {
    }

    static void install(ClassLoader classLoader) {
        try {
            XposedHelpers.findAndHookMethod("android.media.session.MediaSession", classLoader,
                    "setPlaybackState", PlaybackState.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            Object state = param.args[0];
                            if (!(state instanceof PlaybackState)) return;
                            PlaybackState playback = (PlaybackState) state;
                            lastPositionMs = Math.max(0, playback.getPosition());
                            lastPlaying = playback.getState() == PlaybackState.STATE_PLAYING;
                            lastSpeed = playback.getPlaybackSpeed();
                            if (lastSpeed <= 0) lastSpeed = 1.0d;
                            send();
                        }
                    });
        } catch (Throwable error) {
            XposedBridge.log(TAG + ": reporter playback hook failed: " + error);
        }

        try {
            XposedHelpers.findAndHookMethod("android.media.session.MediaSession", classLoader,
                    "setMetadata", MediaMetadata.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            Object meta = param.args[0];
                            if (!(meta instanceof MediaMetadata)) return;
                            MediaMetadata metadata = (MediaMetadata) meta;
                            CharSequence name = metadata.getText(MediaMetadata.METADATA_KEY_TITLE);
                            CharSequence by = metadata.getText(MediaMetadata.METADATA_KEY_ARTIST);
                            long duration = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION);
                            if (name == null || name.length() == 0) return;
                            title = name.toString();
                            artist = by == null ? "" : by.toString();
                            if (duration > 0) durationMs = duration;
                            send();
                        }
                    });
        } catch (Throwable error) {
            XposedBridge.log(TAG + ": reporter metadata hook failed: " + error);
        }

        XposedBridge.log(TAG + ": playback reporter installed");
    }

    private static void send() {
        final JSONObject payload = new JSONObject();
        try {
            payload.put("title", title);
            payload.put("artist", artist);
            payload.put("durationMs", durationMs);
            payload.put("positionMs", lastPositionMs);
            payload.put("isPlaying", lastPlaying);
            payload.put("speed", lastSpeed);
        } catch (Throwable error) {
            return;
        }
        Thread thread = new Thread(new Runnable() {
            @Override public void run() {
                HttpURLConnection connection = null;
                try {
                    connection = (HttpURLConnection) new URL(ENDPOINT).openConnection();
                    connection.setConnectTimeout(500);
                    connection.setReadTimeout(500);
                    connection.setRequestMethod("POST");
                    connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "application/json");
                    OutputStream out = connection.getOutputStream();
                    out.write(payload.toString().getBytes("UTF-8"));
                    out.flush();
                    out.close();
                    connection.getResponseCode();
                } catch (Throwable ignored) {
                    // The main process may not have bound the port yet; next update retries.
                } finally {
                    if (connection != null) connection.disconnect();
                }
            }
        }, "G2LyricsReporter");
        thread.setDaemon(true);
        thread.start();
    }
}