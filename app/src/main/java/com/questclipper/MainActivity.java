package com.questclipper;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** The pop-up menu. */
public class MainActivity extends Activity {
    private static final int WHITE = 0xFFFFFFFF, MUTED = 0xFFA9AFD0, CARD = 0xCC151A33,
            EDGE = 0x33FFFFFF, VIOLET = 0xFF7C5CFF, INDIGO = 0xFF4A3FD1,
            RED = 0xFFFF4D67, DEEPRED = 0xFFC01F45, GREEN = 0xFF4ADE9C;
    private static final String[] VIEWS = {"Whole picture", "More up and down", "Zoomed in"};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private LinearLayout page;
    private ScrollView scroll;
    private Boolean shownRunning;
    private TextView status;
    private boolean inSettings;
    private String open = ""; // which settings card is expanded

    private final Runnable watch = new Runnable() {
        @Override public void run() {
            if (!inSettings) {
                if (shownRunning == null || shownRunning != ClipService.running) home();
                else updateStatus();
            }
            handler.postDelayed(this, 500);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        FrameLayout root = new FrameLayout(this);
        root.addView(new Sky(this));
        page = column();
        page.setPadding(dp(24), dp(20), dp(24), dp(24));
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(page);
        root.addView(scroll);
        setContentView(root);
    }

    @Override protected void onResume() {
        super.onResume();
        shownRunning = null;
        if (inSettings) settings();
        watch.run();
    }

    @Override protected void onPause() { super.onPause(); handler.removeCallbacks(watch); }

    @Override public void onBackPressed() {
        if (inSettings) closeSettings();
        else super.onBackPressed();
    }

    // ---------------------------------------------------------------- main screen

    private void home() {
        boolean on = ClipService.running;
        shownRunning = on;
        page.removeAllViews();

        LinearLayout top = row();
        LinearLayout titles = column();
        TextView name = text("QUEST CLIPPER", 22, WHITE, true);
        name.setLetterSpacing(0.12f);
        titles.addView(name);
        titles.addView(text("Instant replay", 13, MUTED, false));
        top.addView(titles, new LinearLayout.LayoutParams(0, -2, 1));
        TextView gear = button("\u2699", 24, CARD, CARD, v -> {
            inSettings = true;
            settings();
            scroll.scrollTo(0, 0);
        });
        top.addView(gear, new LinearLayout.LayoutParams(dp(52), dp(52)));
        page.addView(top);

        LinearLayout pill = row();
        pill.setPadding(dp(14), dp(8), dp(14), dp(8));
        pill.setBackground(shape(CARD, CARD, 30));
        View dot = new View(this);
        GradientDrawable circle = shape(on ? RED : GREEN, on ? RED : GREEN, 8);
        dot.setBackground(circle);
        if (on) {
            ObjectAnimator pulse = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.25f);
            pulse.setDuration(800);
            pulse.setRepeatCount(ValueAnimator.INFINITE);
            pulse.setRepeatMode(ValueAnimator.REVERSE);
            pulse.start();
        }
        pill.addView(dot, new LinearLayout.LayoutParams(dp(10), dp(10)));
        status = text("", 13, WHITE, false);
        status.setPadding(dp(10), 0, 0, 0);
        pill.addView(status);
        updateStatus();
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(-2, -2);
        pl.gravity = Gravity.CENTER_HORIZONTAL;
        pl.setMargins(0, dp(22), 0, dp(10));
        page.addView(pill, pl);

        if (on) {
            add(page, button("SAVE CLIP", 30, RED, DEEPRED, v -> send(ClipService.SAVE)), 124, 8);
            TextView hint = text("or say \u201C" + Prefs.phrase(this) + "\u201D", 15, MUTED, false);
            hint.setGravity(Gravity.CENTER);
            hint.setPadding(0, dp(8), 0, dp(4));
            page.addView(hint);
        } else {
            add(page, button("\u25B6   Start Replay", 26, VIOLET, INDIGO,
                    v -> askPermission()), 124, 8);
            View save = button("Save Replay", 18, CARD, CARD,
                    v -> toast("Tap Start Replay first"));
            save.setAlpha(0.45f);
            add(page, save, 64, 12);
        }
        add(page, button("Open Clips", 18, CARD, CARD, v -> openClips()), 64, 12);
        if (on) {
            add(page, button("Stop replay", 15, 0x00000000, 0x00000000,
                    v -> send(ClipService.STOP)), 48, 8);
        }
        fadeIn();
    }

    private void updateStatus() {
        if (status == null) return;
        String length = lengthName();
        if (ClipService.running) {
            status.setText("Recording  \u2022  last " + length
                    + (ClipService.fps > 0 ? "  \u2022  " + ClipService.fps + " fps" : ""));
        } else {
            status.setText("Ready  \u2022  " + Prefs.size(this) + "p  \u2022  " + length);
        }
    }

    private String lengthName() {
        for (int i = 0; i < Prefs.SECONDS.length; i++) {
            if (Prefs.SECONDS[i] == Prefs.seconds(this)) return Prefs.LENGTHS[i];
        }
        return Prefs.seconds(this) + " seconds";
    }

    private void send(String action) {
        startService(new Intent(this, ClipService.class).setAction(action));
    }

    private void askPermission() {
        if (!allowed(Prefs.size(this), Prefs.tall(this))) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
            return;
        }
        MediaProjectionManager m = getSystemService(MediaProjectionManager.class);
        startActivityForResult(m.createScreenCaptureIntent(), 2);
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        if (r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) askPermission();
        else toast("The microphone is needed for sound and voice commands");
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (request == 2 && result == RESULT_OK) {
            startForegroundService(new Intent(this, ClipService.class)
                    .putExtra("code", result).putExtra("data", data));
        }
    }

    // ---------------------------------------------------------------- settings

    private void settings() {
        page.removeAllViews();
        status = null;

        LinearLayout top = row();
        top.addView(button("\u2039", 28, CARD, CARD, v -> closeSettings()),
                new LinearLayout.LayoutParams(dp(52), dp(52)));
        TextView title = text("Settings", 22, WHITE, true);
        title.setPadding(dp(16), 0, 0, 0);
        top.addView(title);
        page.addView(top);

        LinearLayout phrase = card("Voice phrase", "\u201C" + Prefs.phrase(this) + "\u201D");
        if (phrase != null) phrases(phrase);

        LinearLayout length = card("Clip length", lengthName());
        if (length != null) {
            for (int i = 0; i < Prefs.SECONDS.length; i++) {
                int s = Prefs.SECONDS[i];
                option(length, Prefs.LENGTHS[i], s == Prefs.seconds(this),
                        () -> Prefs.setSeconds(this, s));
            }
        }

        LinearLayout quality = card("Video quality", Prefs.size(this) + "p");
        if (quality != null) {
            String[] names = {"720p  \u2022  smoothest", "1080p  \u2022  recommended",
                    "1440p  \u2022  sharpest, Wide only"};
            for (int i = 0; i < Prefs.SIZES.length; i++) {
                int s = Prefs.SIZES[i];
                option(quality, names[i], s == Prefs.size(this), () -> {
                    if (allowed(s, Prefs.tall(this))) Prefs.setSize(this, s);
                });
            }
            restartNote(quality);
        }

        LinearLayout shape = card("Video shape", Prefs.tall(this) ? "Tall" : "Wide");
        if (shape != null) {
            option(shape, "Wide", !Prefs.tall(this), () -> Prefs.setTall(this, false));
            option(shape, "Tall", Prefs.tall(this), () -> {
                if (allowed(Prefs.size(this), true)) Prefs.setTall(this, true);
            });
            restartNote(shape);
        }

        LinearLayout view = card("Camera view", VIEWS[Prefs.view(this)]);
        if (view != null) {
            for (int i = 0; i < VIEWS.length; i++) {
                int v = i;
                option(view, VIEWS[i], Prefs.view(this) == i, () -> Prefs.setView(this, v));
            }
            view.addView(note("Try \u201CMore up and down\u201D if you can't see your arms."));
            restartNote(view);
        }

        int ms = Prefs.offset(this);
        String timing = ms == 0 ? "Normal" : Math.abs(ms) + " ms " + (ms > 0 ? "later" : "earlier");
        LinearLayout sound = card("Sound timing", timing);
        if (sound != null) {
            sound.addView(note("If you hear things before you see them, tap Later."));
            LinearLayout buttons = row();
            buttons.addView(button("Earlier", 16, CARD, CARD, v -> nudge(-50)),
                    new LinearLayout.LayoutParams(0, dp(52), 1));
            TextView value = text(timing, 15, WHITE, true);
            value.setGravity(Gravity.CENTER);
            buttons.addView(value, new LinearLayout.LayoutParams(0, dp(52), 1));
            buttons.addView(button("Later", 16, CARD, CARD, v -> nudge(50)),
                    new LinearLayout.LayoutParams(0, dp(52), 1));
            sound.addView(buttons);
            sound.addView(note("Applies to the next clip you save."));
        }
    }

    /** Says why if these two settings can't be used together. */
    private boolean allowed(int size, boolean tall) {
        String problem = Prefs.problem(size, tall);
        if (problem != null) toast(problem);
        return problem == null;
    }

    private void nudge(int by) {
        Prefs.setOffset(this, Math.max(-500, Math.min(500, Prefs.offset(this) + by)));
        settings();
    }

    private void closeSettings() {
        inSettings = false;
        home();
    }

    /** A card that opens and closes. Returns where to put its contents, or null if closed. */
    private LinearLayout card(String title, String value) {
        boolean shown = open.equals(title);
        LinearLayout card = column();
        card.setBackground(shape(CARD, CARD, 20));
        card.setPadding(dp(8), dp(4), dp(8), dp(shown ? 12 : 4));

        LinearLayout head = row();
        head.setPadding(dp(10), dp(12), dp(10), dp(12));
        LinearLayout words = column();
        words.addView(text(title, 17, WHITE, true));
        words.addView(text(value, 13, MUTED, false));
        head.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        head.addView(text(shown ? "\u2212" : "+", 26, VIOLET, true));
        press(head);
        head.setOnClickListener(v -> {
            open = shown ? "" : title;
            settings();
        });
        card.addView(head);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(12), 0, 0);
        page.addView(card, lp);
        return shown ? card : null;
    }

    private void option(LinearLayout box, String label, boolean chosen, Runnable pick) {
        TextView t = button(label + (chosen ? "   \u2713" : ""), 15,
                chosen ? VIOLET : 0x22FFFFFF, chosen ? INDIGO : 0x22FFFFFF, v -> {
                    pick.run();
                    settings();
                });
        add(box, t, 48, 6);
    }

    private void phrases(LinearLayout box) {
        List<String> all = new ArrayList<>(java.util.Arrays.asList(Prefs.PHRASES));
        String mine = Prefs.custom(this);
        if (!mine.isEmpty() && !all.contains(mine)) all.add(mine);
        for (String p : all) {
            option(box, p, p.equals(Prefs.phrase(this)), () -> Prefs.setPhrase(this, p));
        }
        EditText typed = new EditText(this);
        typed.setHint("Type your own phrase");
        typed.setSingleLine(true);
        typed.setTextColor(WHITE);
        typed.setHintTextColor(MUTED);
        typed.setBackgroundTintList(ColorStateList.valueOf(VIOLET));
        box.addView(typed);
        add(box, button("Use my phrase", 15, VIOLET, INDIGO, v -> {
            String phrase = Prefs.clean(typed.getText().toString());
            if (phrase.isEmpty()) { toast("Type a word first"); return; }
            Prefs.setCustom(this, phrase);
            Prefs.setPhrase(this, phrase);
            settings();
        }), 48, 6);
        box.addView(note("Two real words work best, like \u201Chey jarvis\u201D."));
    }

    private void restartNote(LinearLayout box) {
        if (ClipService.running) box.addView(note("Stop and start the replay to use this."));
    }

    // ---------------------------------------------------------------- clips

    /** Opens the headset's gallery; falls back to a list of clips if it won't open. */
    private void openClips() {
        try {
            startActivity(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN,
                    Intent.CATEGORY_APP_GALLERY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            listClips();
        }
    }

    private void listClips() {
        List<String> names = new ArrayList<>();
        List<Uri> uris = new ArrayList<>();
        Uri all = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        try (Cursor c = getContentResolver().query(all,
                new String[]{MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME},
                MediaStore.Video.Media.DISPLAY_NAME + " LIKE 'clip\\_%' ESCAPE '\\'", null,
                MediaStore.Video.Media.DATE_ADDED + " DESC")) {
            while (c != null && c.moveToNext()) {
                uris.add(ContentUris.withAppendedId(all, c.getLong(0)));
                names.add(c.getString(1));
            }
        }
        if (names.isEmpty()) { toast("No clips yet"); return; }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Your clips")
                .setItems(names.toArray(new String[0]), (d, i) -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW)
                                .setDataAndType(uris.get(i), "video/mp4")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                    } catch (Exception e) {
                        toast("Find it in Files, under Movies/QuestClipper");
                    }
                }).show();
    }

    // ---------------------------------------------------------------- building blocks

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private TextView text(String s, int size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setTypeface(Typeface.create(bold ? "sans-serif-medium" : "sans-serif",
                Typeface.NORMAL));
        return t;
    }

    private TextView note(String s) {
        TextView t = text(s, 13, MUTED, false);
        t.setPadding(dp(8), dp(8), dp(8), 0);
        return t;
    }

    private TextView button(String label, int size, int from, int to, View.OnClickListener l) {
        TextView t = text(label, size, WHITE, true);
        t.setGravity(Gravity.CENTER);
        GradientDrawable fill = shape(from, to, 20);
        t.setBackground(new RippleDrawable(ColorStateList.valueOf(0x55FFFFFF), fill,
                shape(WHITE, WHITE, 20)));
        if (from == VIOLET || from == RED) t.setElevation(dp(8));
        t.setOnClickListener(l);
        press(t);
        return t;
    }

    /** Buttons grow a little when you point at them and dip when pressed. */
    private void press(View v) {
        v.setOnHoverListener((view, e) -> {
            if (e.getAction() == MotionEvent.ACTION_HOVER_ENTER) scale(view, 1.025f);
            else if (e.getAction() == MotionEvent.ACTION_HOVER_EXIT) scale(view, 1f);
            return false;
        });
        v.setOnTouchListener((view, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) scale(view, 0.96f);
            else if (e.getAction() == MotionEvent.ACTION_UP
                    || e.getAction() == MotionEvent.ACTION_CANCEL) scale(view, 1f);
            return false;
        });
    }

    private static void scale(View v, float to) {
        v.animate().scaleX(to).scaleY(to).setDuration(110).start();
    }

    private void fadeIn() {
        page.setAlpha(0f);
        page.setTranslationY(dp(8));
        page.animate().alpha(1f).translationY(0).setDuration(220).start();
    }

    private void add(ViewGroup to, View v, int height, int gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(height));
        lp.setMargins(0, dp(gap), 0, 0);
        to.addView(v, lp);
    }

    private GradientDrawable shape(int from, int to, int radius) {
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{from, to});
        d.setCornerRadius(dp(radius));
        if (from != 0) d.setStroke(dp(1), EDGE);
        return d;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    /** Night sky with stars and three layers of mountains. */
    private static final class Sky extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Sky(Context c) { super(c); }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            paint.setShader(new LinearGradient(0, 0, 0, h,
                    new int[]{0xFF070920, 0xFF1D1C4E, 0xFF4B2E73},
                    new float[]{0, 0.55f, 1}, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, paint);
            paint.setShader(null);

            Random r = new Random(7); // same stars every time
            for (int i = 0; i < 90; i++) {
                paint.setColor(Color.argb(60 + r.nextInt(150), 255, 255, 255));
                c.drawCircle(r.nextFloat() * w, r.nextFloat() * h * 0.6f,
                        0.6f + r.nextFloat() * 1.6f, paint);
            }
            ridge(c, 0xFF34275F, w, h, .72f, .62f, .70f, .55f, .68f, .60f, .66f);
            ridge(c, 0xFF221C47, w, h, .80f, .72f, .83f, .70f, .76f, .84f, .74f);
            ridge(c, 0xFF100F28, w, h, .88f, .93f, .84f, .91f, .95f, .86f, .90f);
        }

        private void ridge(Canvas c, int color, float w, float h, float... y) {
            Path p = new Path();
            p.moveTo(0, h);
            for (int i = 0; i < y.length; i++) p.lineTo(w * i / (y.length - 1), h * y[i]);
            p.lineTo(w, h);
            p.close();
            paint.setColor(color);
            c.drawPath(p, paint);
        }
    }
}
