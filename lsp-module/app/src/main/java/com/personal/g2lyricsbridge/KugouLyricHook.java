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
 * Kugou Music "concept" edition (com.kugou.android.lite) lyric source.
 *
 * <p>Kugou never exposes LRC text. The network payload is a binary {@code krc} buffer that is
 * decrypted and parsed inside the app, and the only object that survives that pipeline is
 * {@code com.kugou.framework.lyric.LyricData} — a Parcelable whose fields are renamed by R8 into
 * single letters but whose <em>types</em> cannot be renamed:
 *
 * <pre>
 *   long[]                  c, d          per-line begin / end (or begin / duration)
 *   String[][]              e             per-line text, already split into segments
 *   long[][]                f, g          per-segment begin / duration
 *   String[][]              h, i          translation / romanization (ignored)
 * </pre>
 *
 * <p>{@code LyricData} is a plain model: every consumer (full screen lyric, lock screen lyric,
 * desktop lyric, status bar lyric) calls its no-argument getters, so hooking those getters is
 * enough to observe the timeline no matter which surface is open. We hook every no-argument getter
 * whose return type is one of the array shapes above, then read the whole object reflectively in
 * the after-hook.
 *
 * <p>Playback position plus title/artist do NOT come from here: the framework
 * {@code MediaSession} hooks in {@link Md3LyricsHook} supply them.
 */
final class KugouLyricHook {

    private static final String TAG = "G2LyricsBridge";
    private static final String CLASS_DATA = "com.kugou.framework.lyric.LyricData";

    /** Same payload arriving from several getters must not restart the song. */
    private static volatile String lastSignature = "";
    private static volatile long lastAtMs;

    private KugouLyricHook() {
    }

    static void install(ClassLoader classLoader, final Md3LyricsHook.LyricsStore store) {
        Class<?> data = XposedHelpers.findClassIfExists(CLASS_DATA, classLoader);
        if (data == null) {
            store.setStatus("kugou: LyricData not found");
            XposedBridge.log(TAG + ": kugou LyricData missing");
            return;
        }

        int hooks = 0;
        try {
            for (Method method : data.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers())) continue;
                if (method.getParameterTypes().length != 0) continue;
                Class<?> ret = method.getReturnType();
                boolean interesting = ret == String[][].class || ret == long[].class
                        || ret == long[][].class || ret == String.class
                        || ret == List.class || ret == java.util.HashMap.class;
                if (!interesting) continue;
                hookGetter(method, store);
                hooks++;
            }
        } catch (Throwable error) {
            XposedBridge.log(TAG + ": kugou getter scan failed: " + error);
        }

        store.setStatus("kugou: LyricData getters=" + hooks);
        XposedBridge.log(TAG + ": kugou LyricData getters hooked=" + hooks);
    }

    private static void hookGetter(Method method, final Md3LyricsHook.LyricsStore store) {
        final String name = method.getName();
        try {
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    harvest(param.thisObject, name, store);
                }
            });
        } catch (Throwable error) {
            XposedBridge.log(TAG + ": kugou getter hook failed for " + name + ": " + error);
        }
    }

    // ── timeline extraction ───────────────────────────────────────────────────────

    private static void harvest(Object data, String getter, Md3LyricsHook.LyricsStore store) {
        if (data == null) return;

        long[] first = asLongArray(read(data, "c"));
        long[] second = asLongArray(read(data, "d"));
        String[][] texts = asStringMatrix(read(data, "e"));
        long[][] segBegin = asLongMatrix(read(data, "f"));
        long[][] segDur = asLongMatrix(read(data, "g"));
        if (texts != null && texts.length >= 2) {
            store.noteCall("kugou diag c=" + size(first) + " d=" + size(second)
                    + " e=" + size(texts) + " f=" + size(segBegin) + " g=" + size(segDur)
                    + " c=" + head(first, 6) + " d=" + head(second, 6)
                    + " f0=" + row(segBegin, 0) + " f1=" + row(segBegin, 1)
                    + " g0=" + row(segDur, 0));
        }

        if (texts == null || texts.length < 2) {
            // Nothing usable yet (object still being filled in). Keep the diagnostic fresh
            // only when the getter shows up for the first time.
            if ("c".equals(getter)) noteDiagnostic(data, first, second, texts, segBegin, segDur, store);
            return;
        }

        List<LyricMapParser.Line> lines = build(texts, first, second, segBegin, segDur);
        if (lines.size() < 2) return;

        String signature = lines.size() + "|" + lines.get(0).text + "|" + lines.get(0).begin;
        long now = android.os.SystemClock.elapsedRealtime();
        if (signature.equals(lastSignature) && now - lastAtMs < 3000L) return;
        lastSignature = signature;
        lastAtMs = now;

        store.noteSetSong();
        store.setExternalSong(lines, "kugou: " + lines.size() + " lines");
        LyricsForwarder.publish(lines, "kugou: " + lines.size() + " lines");
        store.noteCall("kugou " + getter + " lines=" + lines.size()
                + " starts=" + (first == null ? 0 : first.length)
                + " ends=" + (second == null ? 0 : second.length)
                + " segs=" + (segBegin == null ? 0 : segBegin.length)
                + " first=\"" + clip(lines.get(0).text) + "\"");
        XposedBridge.log(TAG + ": kugou lyric lines=" + lines.size());
    }

    /** Turns the KRC arrays into {@link LyricMapParser.Line} values. */
    private static List<LyricMapParser.Line> build(String[][] texts, long[] first, long[] second,
                                                   long[][] segBegin, long[][] segDur) {
        List<LyricMapParser.Line> out = new ArrayList<>(texts.length);
        // KRC keeps one extra timestamp (the "lyric begins" marker), so the per-line array is
        // one longer than the text array; the extra trailing value doubles as the last line end.
        boolean perLineTimes = first != null && first.length >= texts.length && ascending(first);
        boolean secondIsDuration = second != null && second.length >= texts.length && !secondIsEnd(second, first);

        for (int i = 0; i < texts.length; i++) {
            String text = join(texts[i]);
            if (text.isEmpty()) continue;

            long begin;
            long end = 0L;
            if (perLineTimes) {
                begin = first[i];
                if (i + 1 < first.length && first[i + 1] > begin) {
                    end = first[i + 1];
                } else if (second != null && second.length == texts.length) {
                    end = begin + (secondIsDuration ? second[i] : Math.max(0, second[i] - begin));
                }
            } else if (segBegin != null && segBegin.length == texts.length && segBegin[i] != null
                    && segBegin[i].length > 0) {
                begin = segBegin[i][0];
                int last = segBegin[i].length - 1;
                end = segBegin[i][last];
                if (segDur != null && segDur.length == texts.length && segDur[i] != null
                        && segDur[i].length > last) {
                    end += segDur[i][last];
                }
            } else {
                continue;
            }
            if (begin < 0) begin = 0;
            if (end <= begin || end - begin > 20000L) {
                end = begin + (end > begin ? 20000L : 5000L);
            }
            out.add(new LyricMapParser.Line(begin, end, text));
        }

        LyricMapParser.sortLines(out);
        // Keep every line open until the next one starts, otherwise the glasses show "no current
        // line" whenever the model's own end time lands before the next sentence.
        List<LyricMapParser.Line> filled = new ArrayList<>(out.size());
        for (int i = 0; i < out.size(); i++) {
            LyricMapParser.Line line = out.get(i);
            long end = line.end;
            if (i + 1 < out.size()) {
                long next = out.get(i + 1).begin;
                if (next > line.begin) end = next;
            }
            filled.add(new LyricMapParser.Line(line.begin, Math.max(end, line.begin + 1), line.text));
        }
        return filled;
    }

    private static boolean ascending(long[] values) {
        int limit = Math.min(values.length, 12);
        for (int i = 1; i < limit; i++) {
            if (values[i] < values[i - 1]) return false;
        }
        return true;
    }

    /** {@code d} holds either per-line durations or per-line end times; tell them apart. */
    private static boolean secondIsEnd(long[] second, long[] first) {
        if (first == null || first.length == 0 || second.length == 0) return false;
        return second[0] >= first[0] && second[0] < first[0] + 600000L
                && second[0] - first[0] > 1000L;
    }

    private static void noteDiagnostic(Object data, long[] first, long[] second, String[][] texts,
                                       long[][] segBegin, long[][] segDur,
                                       Md3LyricsHook.LyricsStore store) {
        store.noteCall("kugou diag c=" + size(first) + " d=" + size(second)
                + " e=" + size(texts) + " f=" + size(segBegin) + " g=" + size(segDur)
                + " c0=" + head(first) + " d0=" + head(second)
                + " f0=" + (segBegin != null && segBegin.length > 0 ? head(segBegin[0]) : "-"));
    }

    // ── small helpers ─────────────────────────────────────────────────────────────

    /** KRC splits a line into segments; joining without a separator keeps CJK intact. */
    private static String join(String[] parts) {
        if (parts == null || parts.length == 0) return "";
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (part == null) continue;
            out.append(part);
        }
        return out.toString().replace('\u00a0', ' ').replace('\ufeff', ' ').trim();
    }

    private static int size(Object array) {
        return array == null ? 0 : java.lang.reflect.Array.getLength(array);
    }

    private static String head(long[] values) {
        return head(values, 3);
    }

    private static String head(long[] values, int count) {
        if (values == null || values.length == 0) return "-";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < values.length && i < count; i++) {
            if (i > 0) out.append('/');
            out.append(values[i]);
        }
        return out.toString();
    }

    private static String row(long[][] matrix, int index) {
        if (matrix == null || matrix.length <= index || matrix[index] == null) return "-";
        long[] values = matrix[index];
        return values.length + ":" + head(values, 4);
    }

    private static String clip(String value) {
        if (value == null) return "null";
        return value.length() > 20 ? value.substring(0, 20) + "…" : value;
    }

    private static Object read(Object target, String fieldName) {
        Class<?> type = target.getClass();
        int guard = 0;
        while (type != null && type != Object.class && guard++ < 4) {
            try {
                Field field = type.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static long[] asLongArray(Object value) {
        return value instanceof long[] ? (long[]) value : null;
    }

    private static long[][] asLongMatrix(Object value) {
        return value instanceof long[][] ? (long[][]) value : null;
    }

    private static String[][] asStringMatrix(Object value) {
        return value instanceof String[][] ? (String[][]) value : null;
    }
}