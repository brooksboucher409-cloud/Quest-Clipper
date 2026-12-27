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
}
