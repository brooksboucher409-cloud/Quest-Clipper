package com.questclipper;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    static final String[] PHRASES = {"clip that", "clip it", "save that"};
    static final int[] SECONDS = {15, 30, 45, 60, 120};
    static final String[] LENGTHS = {"15 seconds", "30 seconds", "45 seconds", "1 minute", "2 minutes"};

    private static SharedPreferences p(Context c) {
        return c.getSharedPreferences("clipper", Context.MODE_PRIVATE);
    }
    static String phrase(Context c) { return p(c).getString("phrase", PHRASES[0]); }
    static int seconds(Context c) { return p(c).getInt("seconds", 30); }
    static void setPhrase(Context c, String v) { p(c).edit().putString("phrase", v).apply(); }
    static void setSeconds(Context c, int v) { p(c).edit().putInt("seconds", v).apply(); }

    static final int[] SIZES = {720, 1080};

    static String custom(Context c) { return p(c).getString("custom", ""); }
    static int size(Context c) { return Math.min(1080, p(c).getInt("size", 1080)); }
    static boolean tall(Context c) { return p(c).getBoolean("tall", false); }
    static void setCustom(Context c, String v) { p(c).edit().putString("custom", v).apply(); }
    static void setSize(Context c, int v) { p(c).edit().putInt("size", v).apply(); }
    static void setTall(Context c, boolean v) { p(c).edit().putBoolean("tall", v).apply(); }

    /** 0 = whole picture, 1 = more up and down, 2 = zoomed in. */
    static int view(Context c) { return p(c).getInt("view", 0); }
    static void setView(Context c, int v) { p(c).edit().putInt("view", v).apply(); }
    /** Milliseconds the sound is moved later (negative = earlier) in saved clips. */
    static int offset(Context c) { return p(c).getInt("offset", 0); }
    static void setOffset(Context c, int v) { p(c).edit().putInt("offset", v).apply(); }

    /** The settings that can't be used together, or null if this pair is fine. */
    static String problem(int size, boolean tall) {
        int w = tall ? size : size * 16 / 9;
        int h = tall ? size * 16 / 9 : size;
        // 1440 x 2560 came out scrambled on a real headset.
        boolean bad = size == 1440 && tall;
        if (!bad) {
            // Also ask the headset's video chip about this size.
            android.media.MediaCodec codec = null;
            try {
                codec = android.media.MediaCodec.createEncoderByType("video/avc");
                bad = !codec.getCodecInfo().getCapabilitiesForType("video/avc")
                        .getVideoCapabilities().isSizeSupported(w, h);
            } catch (Exception ignored) {
            } finally {
                if (codec != null) codec.release();
            }
        }
        return bad ? "Can't use the combination of " + size + "p and "
                + (tall ? "Tall" : "Wide") : null;
    }

    /** The voice engine only understands lowercase words. */
    static String clean(String s) {
        return s.toLowerCase(java.util.Locale.US).replaceAll("[^a-z' ]", " ")
                .replaceAll(" +", " ").trim();
    }
}
