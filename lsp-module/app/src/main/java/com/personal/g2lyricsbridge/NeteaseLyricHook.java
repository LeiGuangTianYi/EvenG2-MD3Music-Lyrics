package com.personal.g2lyricsbridge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * NetEase Cloud Music (com.netease.cloudmusic) lyric source.
 *
 * <p>NetEase never hands us a plain {@code Map}. Two layers carry the timeline:
 *
 * <ol>
 *   <li>{@code meta.LyricData} — the raw payload: {@code lrc}/{@code yrc}/{@code videoLrc}
 *   strings straight off the network. Its string getters are what every consumer above calls
 *   before parsing, and they survive R8 because the class name is stable.</li>
 *   <li>{@code meta.LyricInfo} — the parsed model with {@code sortLines}. Only some surfaces
 *   (full lyric page, status bar lyric) build it.</li>
 * </ol>
 *
 * <p>Hooking layer 1 is the safer bet: whatever NetEase decides to render, it must read the raw
 * text first. We therefore hook every String-returning method on {@code LyricData}, keep the
 * first payload that looks like real lyrics, and parse the LRC/YRC ourselves. Layer 2 is still
 * hooked as a bonus so a parsed model wins whenever it appears.
 *
 * <p>Playback position and title/artist are NOT taken from here: the framework
 * {@code MediaSession} hooks in {@link Md3LyricsHook} supply them.
 */
final class NeteaseLyricHook {

    private static final String TAG = "G2LyricsBridge";
    private static final String CLASS_INFO = "com.netease.cloudmusic.meta.LyricInfo";
    private static final String CLASS_DATA = "com.netease.cloudmusic.meta.LyricData";

    private static final String[] LINE_BEGIN = {"begin", "start", "startTime", "time", "startMs", "b"};
    private static final String[] LINE_END = {"end", "stop", "endTime", "stopTime", "endMs", "e"};
    private static final String[] LINE_TEXT = {"text", "content", "lyric", "words", "sentence", "t"};

    /** Same payload arriving from several getters must not restart the song. */
    private static volatile int lastRawHash;
    private static volatile long lastRawAtMs;

    private NeteaseLyricHook() {
    }

    static void install(ClassLoader classLoader, final Md3LyricsHook.LyricsStore store) {
        Class<?> info = XposedHelpers.findClassIfExists(CLASS_INFO, classLoader);
        Class<?> data = XposedHelpers.findClassIfExists(CLASS_DATA, classLoader);
        if (info == null && data == null) {
            store.setStatus("netease: lyric classes not found");
            XposedBridge.log(TAG + ": netease lyric classes missing");
            return;
        }

        int factoryHooks = 0;
        int dataHooks = 0;

        if (info != null) {
            try {
                for (Method method : info.getDeclaredMethods()) {
                    if (!Modifier.isStatic(method.getModifiers())) continue;
                    if (method.getReturnType() != info) continue;
                    hookFactory(method, store);
                    factoryHooks++;
                }
            } catch (Throwable error) {
                XposedBridge.log(TAG + ": netease factory scan failed: " + error);
            }
            try {
                XposedHelpers.findAndHookMethod(info, "setSortLines", List.class, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        harvestInfo(param.thisObject, store);
                    }
                });
            } catch (Throwable error) {
                XposedBridge.log(TAG + ": netease setSortLines hook failed: " + error);
            }
        }

        if (data != null) {
            try {
                for (Method method : data.getDeclaredMethods()) {
                    if (Modifier.isStatic(method.getModifiers())) continue;
                    Class<?> ret = method.getReturnType();
                    if (ret != String.class && ret != CharSequence.class) continue;
                    if (method.getParameterTypes().length > 1) continue;
                    if (isSecondary(method.getName())) continue;
                    hookRawText(data, method, store);
                    dataHooks++;
                }
            } catch (Throwable error) {
                XposedBridge.log(TAG + ": netease data scan failed: " + error);
            }
        }

        store.setStatus("netease: factories=" + factoryHooks + " raw=" + dataHooks);
        XposedBridge.log(TAG + ": netease hooks factories=" + factoryHooks + " raw=" + dataHooks);
    }

    private static void hookFactory(Method method, final Md3LyricsHook.LyricsStore store) {
        try {
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    harvestInfo(param.getResult(), store);
                }
            });
        } catch (Throwable error) {
            XposedBridge.log(TAG + ": netease hookMethod failed for " + method.getName() + ": " + error);
        }
    }

    /** Hooks one raw-text getter on LyricData so the LRC/YRC string is copied out on read. */
    /**
     * Translation, romanization and video subtitles arrive as separate strings off the same
     * object; on the glasses they would replace the real lyric with pinyin or a translation.
     * Only the main LRC/YRC payload is kept.
     */
    private static boolean isSecondary(String name) {
        return name.contains("Rome") || name.contains("Translate") || name.contains("VideoLrc");
    }

    private static void hookRawText(Class<?> data, Method method, final Md3LyricsHook.LyricsStore store) {
        final String name = method.getName();
        try {
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    Object result = param.getResult();
                    if (!(result instanceof CharSequence)) return;
                    noteRaw(param.thisObject, result.toString(), name, store);
                }
            });
        } catch (Throwable error) {
            XposedBridge.log(TAG + ": netease raw hook failed for " + name + ": " + error);
        }
    }

    // ── layer 2: parsed model ─────────────────────────────────────────────────────

    /** Copies {@code sortLines} out of a LyricInfo instance into the shared store. */
    private static void harvestInfo(Object info, Md3LyricsHook.LyricsStore store) {
        if (info == null) return;
        try {
            Object linesValue = field(info, "sortLines");
            if (!(linesValue instanceof List)) {
                linesValue = firstListField(info);
            }
            if (!(linesValue instanceof List)) return;
            List<?> rawLines = (List<?>) linesValue;
            if (rawLines.isEmpty()) return;

            List<LyricMapParser.Line> lines = new ArrayList<>();
            for (Object element : rawLines) {
                LyricMapParser.Line line = toLine(element);
                if (line != null) lines.add(line);
            }
            LyricMapParser.sortLines(lines);
            if (lines.isEmpty()) return;

            long offset = asLong(field(info, "offsetTime"));
            if (offset != 0) {
                List<LyricMapParser.Line> shifted = new ArrayList<>(lines.size());
                for (LyricMapParser.Line line : lines) {
                    long begin = Math.max(0, line.begin + offset);
                    long end = Math.max(begin + 1, line.end + offset);
                    shifted.add(new LyricMapParser.Line(begin, end, line.text));
                }
                lines = shifted;
            }

            store.noteSetSong();
            store.setExternalSong(lines, "netease: " + lines.size() + " lines");
            store.noteCall("LyricInfo " + lines.size() + " lines offset=" + offset);
            XposedBridge.log(TAG + ": netease LyricInfo lines=" + lines.size());
        } catch (Throwable error) {
            XposedBridge.log(TAG + ": netease info harvest failed: " + error);
        }
    }

    private static LyricMapParser.Line toLine(Object element) {
        if (element == null) return null;
        String text = asString(field(element, LINE_TEXT));
        if (text == null) text = firstStringField(element);
        if (text == null) return null;
        text = text.trim();
        if (text.isEmpty()) return null;

        long begin = asLong(field(element, LINE_BEGIN));
        long end = asLong(field(element, LINE_END));
        if (begin <= 0) {
            begin = firstLongField(element);
        }
        if (begin < 0) begin = 0;
        if (end <= begin) end = begin + 1;
        return new LyricMapParser.Line(begin, end, text);
    }

    // ── layer 1: raw text ─────────────────────────────────────────────────────────

    /** Keeps a raw lyric string if it parses, throttled so repeated reads stay cheap. */
    private static void noteRaw(Object data, String raw, String source, Md3LyricsHook.LyricsStore store) {
        if (raw == null) return;
        if (raw.length() < 12 || raw.indexOf('[') < 0) return;

        int hash = raw.hashCode();
        long now = android.os.SystemClock.elapsedRealtime();
        if (hash == lastRawHash && now - lastRawAtMs < 3000L) return;

        List<LyricMapParser.Line> lines = parse(raw);
        if (lines.size() < 2) return;

        long offset = asLong(field(data, "lyricUserOffset"));
        if (Math.abs(offset) < 10L) offset = 0L;  // -1 is NetEase's "unset" sentinel
        if (offset != 0) {
            List<LyricMapParser.Line> shifted = new ArrayList<>(lines.size());
            for (LyricMapParser.Line line : lines) {
                long begin = Math.max(0, line.begin + offset);
                long end = Math.max(begin + 1, line.end + offset);
                shifted.add(new LyricMapParser.Line(begin, end, line.text));
            }
            lines = shifted;
        }

        lastRawHash = hash;
        lastRawAtMs = now;
        store.noteSetSong();
        store.setExternalSong(lines, "netease: " + lines.size() + " lines");
        store.noteCall("raw " + source + " len=" + raw.length() + " lines=" + lines.size()
                + " offset=" + offset + " first=\"" + clip(lines.get(0).text) + "\"");
        XposedBridge.log(TAG + ": netease raw " + source + " lines=" + lines.size());
    }

    /** Parses standard LRC first, then falls back to per-character YRC. */
    static List<LyricMapParser.Line> parse(String raw) {
        List<LyricMapParser.Line> lines = parseLrc(raw);
        if (lines.size() < 2) {
            List<LyricMapParser.Line> yrc = parseYrc(raw);
            if (yrc.size() > lines.size()) lines = yrc;
        }
        return fillEnds(lines);
    }

    private static List<LyricMapParser.Line> parseLrc(String raw) {
        List<LyricMapParser.Line> out = new ArrayList<>();
        for (String row : raw.split("\n")) {
            String line = row.trim();
            if (line.length() < 2 || line.charAt(0) != '[') continue;

            List<Long> stamps = new ArrayList<>();
            int pos = 0;
            int textStart = 0;
            while (pos < line.length() && line.charAt(pos) == '[') {
                int close = line.indexOf(']', pos);
                if (close < 0) break;
                long stamp = parseStamp(line.substring(pos + 1, close));
                if (stamp < 0) break;
                stamps.add(stamp);
                pos = close + 1;
                textStart = pos;
            }
            if (stamps.isEmpty()) continue;

            String text = cleanText(line.substring(textStart));
            if (text.isEmpty()) continue;
            for (Long stamp : stamps) {
                out.add(new LyricMapParser.Line(stamp, stamp + 1, text));
            }
        }
        LyricMapParser.sortLines(out);
        return out;
    }

    /** YRC: {@code [start,duration](start,dur,0)字(..)字} — we only need the line. */
    private static List<LyricMapParser.Line> parseYrc(String raw) {
        List<LyricMapParser.Line> out = new ArrayList<>();
        for (String row : raw.split("\n")) {
            String line = row.trim();
            if (line.length() < 4 || line.charAt(0) != '[') continue;
            int close = line.indexOf(']');
            if (close < 0) continue;
            String head = line.substring(1, close);
            int comma = head.indexOf(',');
            if (comma <= 0) continue;
            String time = head.substring(0, comma).trim();
            if (!isNumber(time)) continue;
            long begin = Long.parseLong(time);
            String text = cleanText(stripTags(line.substring(close + 1)));
            if (text.isEmpty()) continue;
            out.add(new LyricMapParser.Line(begin, begin + 1, text));
        }
        LyricMapParser.sortLines(out);
        return out;
    }

    /** {@code [mm:ss.xx]} / {@code [mm:ss:xx]} → milliseconds; -1 when it is not a stamp. */
    private static long parseStamp(String inner) {
        String value = inner.trim();
        int colon = value.indexOf(':');
        if (colon <= 0) return -1;
        String minutes = value.substring(0, colon).trim();
        String rest = value.substring(colon + 1).trim();
        int dot = rest.indexOf('.');
        if (dot < 0) dot = rest.indexOf(':');
        String seconds = dot >= 0 ? rest.substring(0, dot).trim() : rest;
        String frac = dot >= 0 ? rest.substring(dot + 1).trim() : "";
        if (!isNumber(minutes) || !isNumber(seconds)) return -1;
        if (!frac.isEmpty() && !isNumber(frac)) return -1;
        long ms = 0;
        if (!frac.isEmpty()) {
            if (frac.length() == 1) ms = Long.parseLong(frac) * 100L;
            else if (frac.length() == 2) ms = Long.parseLong(frac) * 10L;
            else ms = Long.parseLong(frac.substring(0, 3));
        }
        return (Long.parseLong(minutes) * 60L + Long.parseLong(seconds)) * 1000L + ms;
    }

    /** Removes YRC word tags {@code (1234,567,0)} and collapses whitespace. */
    private static String stripTags(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int pos = 0;
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (c == '(') {
                int close = text.indexOf(')', pos);
                if (close > pos) {
                    String inner = text.substring(pos + 1, close);
                    if (inner.indexOf(',') > 0) {
                        pos = close + 1;
                        continue;
                    }
                }
            }
            out.append(c);
            pos++;
        }
        return out.toString();
    }

    private static String cleanText(String text) {
        String value = text.replace('\u00a0', ' ').replace('\ufeff', ' ').trim();
        // Drop translation-only/credit-only markers NetEase puts inline.
        if (value.isEmpty()) return "";
        return value;
    }

    private static List<LyricMapParser.Line> fillEnds(List<LyricMapParser.Line> lines) {
        if (lines.isEmpty()) return lines;
        List<LyricMapParser.Line> out = new ArrayList<>(lines.size());
        for (int i = 0; i < lines.size(); i++) {
            LyricMapParser.Line line = lines.get(i);
            long end;
            if (i + 1 < lines.size()) {
                end = lines.get(i + 1).begin;
                if (end <= line.begin) end = line.begin + 1;
                if (end - line.begin > 20000L) end = line.begin + 20000L;
            } else {
                end = line.begin + 8000L;
            }
            out.add(new LyricMapParser.Line(line.begin, end, line.text));
        }
        return out;
    }

    private static boolean isNumber(String value) {
        if (value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    // ── reflection helpers ────────────────────────────────────────────────────────

    private static String clip(String value) {
        if (value == null) return "null";
        return value.length() > 24 ? value.substring(0, 24) + "…" : value;
    }

    private static Object field(Object target, String[] candidates) {
        if (target == null) return null;
        Class<?> type = target.getClass();
        int guard = 0;
        while (type != null && type != Object.class && guard++ < 4) {
            for (String name : candidates) {
                try {
                    Field field = type.getDeclaredField(name);
                    field.setAccessible(true);
                    return field.get(target);
                } catch (Throwable ignored) {
                    // try next candidate
                }
            }
            type = type.getSuperclass();
        }
        return null;
    }

    private static Object field(Object target, String name) {
        return field(target, new String[]{name});
    }

    private static Object firstListField(Object target) {
        for (Object value : values(target)) {
            if (value instanceof List) return value;
        }
        return null;
    }

    private static String firstStringField(Object target) {
        for (Object value : values(target)) {
            if (value instanceof String && !((String) value).trim().isEmpty()) return (String) value;
        }
        return null;
    }

    private static long firstLongField(Object target) {
        long best = -1L;
        for (Object value : values(target)) {
            if (value instanceof Number) {
                long candidate = ((Number) value).longValue();
                if (best < 0 || candidate < best) best = candidate;
            }
        }
        return best < 0 ? 0L : best;
    }

    private static List<Object> values(Object target) {
        List<Object> out = new ArrayList<>();
        if (target == null) return out;
        Class<?> type = target.getClass();
        int guard = 0;
        while (type != null && type != Object.class && guard++ < 4) {
            for (Field field : type.getDeclaredFields()) {
                try {
                    field.setAccessible(true);
                    out.add(field.get(target));
                } catch (Throwable ignored) {
                    // skip
                }
            }
            type = type.getSuperclass();
        }
        return out;
    }

    private static long asLong(Object value) {
        if (value instanceof Number) return ((Number) value).longValue();
        if (value instanceof CharSequence) {
            try {
                return Long.parseLong(value.toString().trim());
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    private static String asString(Object value) {
        return value instanceof CharSequence ? value.toString() : null;
    }
}