package com.questclipper;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentUris;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.widget.*;

import java.util.ArrayList;
import java.util.List;

/** The pop-up menu. */
public class MainActivity extends Activity {
    private static final int PURPLE = 0xFF4A4596, PANEL = 0xFF121629, RED = 0xFFC62838;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private LinearLayout panel;
    private Boolean shownRunning;

    private final Runnable watch = new Runnable() {
        @Override public void run() {
            if (shownRunning == null || shownRunning != ClipService.running) draw();
            handler.postDelayed(this, 300);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        FrameLayout root = new FrameLayout(this);
        root.addView(new Mountains(this));
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(20), dp(12), dp(20), dp(20));
        panel.setBackground(box(0xF0121629, PURPLE));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER);
        lp.setMargins(dp(16), dp(16), dp(16), dp(16));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(panel);
        root.addView(scroll, lp);
        setContentView(root);
    }

    @Override protected void onResume() { super.onResume(); shownRunning = null; watch.run(); }
    @Override protected void onPause() { super.onPause(); handler.removeCallbacks(watch); }

    private void draw() {
        boolean on = ClipService.running;
        shownRunning = on;
        panel.removeAllViews();

        TextView gear = text("\u2699", 32);
        gear.setGravity(Gravity.CENTER);
        gear.setBackground(box(PANEL, PURPLE));
        gear.setOnClickListener(v -> settings());
        LinearLayout.LayoutParams g = new LinearLayout.LayoutParams(dp(56), dp(56));
        g.gravity = Gravity.END;
        panel.addView(gear, g);

        if (on) {
            add(button("Save", 30, RED, 0xFFFF6B78, v -> send(ClipService.SAVE)), 100);
            TextView hint = text("You can also save by saying \"" + Prefs.phrase(this) + "\"", 14);
            hint.setGravity(Gravity.CENTER);
            hint.setAlpha(0.75f);
            panel.addView(hint);
        } else {
            add(button("\u25B6   Start Replay", 28, PANEL, PURPLE, v -> askPermission()), 100);
            View save = button("Save Replay", 20, PANEL, PURPLE,
                    v -> toast("Tap Start Replay first"));
            save.setAlpha(0.5f);
            add(save, 64);
        }
        add(button("Open Clips", 20, PANEL, PURPLE, v -> openClips()), 64);
        if (on) {
            TextView stop = text("Stop replay", 14);
            stop.setGravity(Gravity.CENTER);
            stop.setPadding(0, dp(16), 0, 0);
            stop.setOnClickListener(v -> send(ClipService.STOP));
            panel.addView(stop);
        }
    }

    private void send(String action) {
        startService(new Intent(this, ClipService.class).setAction(action));
    }

    private void askPermission() {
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

    private void settings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(8));

        phraseSection(section(box, "Voice phrase"));

        LinearLayout length = section(box, "Clip length");
        int chosen = 0;
        for (int i = 0; i < Prefs.SECONDS.length; i++) {
            if (Prefs.SECONDS[i] == Prefs.seconds(this)) chosen = i;
        }
        length.addView(choices(Prefs.LENGTHS, chosen,
                i -> Prefs.setSeconds(this, Prefs.SECONDS[i])));

        LinearLayout quality = section(box, "Video quality");
        chosen = 1;
        for (int i = 0; i < Prefs.SIZES.length; i++) {
            if (Prefs.SIZES[i] == Prefs.size(this)) chosen = i;
        }
        quality.addView(choices(new String[]{"720p", "1080p", "1440p"}, chosen,
                i -> Prefs.setSize(this, Prefs.SIZES[i])));
        quality.addView(note("Stop and start the replay to use a new quality."));

        LinearLayout shape = section(box, "Video shape");
        shape.addView(choices(new String[]{"Wide", "Tall"}, Prefs.tall(this) ? 1 : 0,
                i -> Prefs.setTall(this, i == 1)));
        shape.addView(note("Tall cuts off the sides. Stop and start the replay to change it."));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Settings").setView(scroll).setPositiveButton("Done", null)
                .setOnDismissListener(d -> draw()).show();
    }

    /** A menu that opens and closes when you tap its + or - title. */
    private LinearLayout section(LinearLayout box, String title) {
        TextView head = button("+   " + title, 18, PANEL, PURPLE, null);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(16), dp(12), dp(16), dp(12));
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(12), dp(4), dp(12), dp(4));
        body.setVisibility(View.GONE);
        head.setOnClickListener(v -> {
            boolean open = body.getVisibility() != View.VISIBLE;
            body.setVisibility(open ? View.VISIBLE : View.GONE);
            head.setText((open ? "-   " : "+   ") + title);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(8), 0, 0);
        box.addView(head, lp);
        box.addView(body);
        return body;
    }

    private void phraseSection(LinearLayout body) {
        body.removeAllViews();
        List<String> phrases = new ArrayList<>(java.util.Arrays.asList(Prefs.PHRASES));
        String mine = Prefs.custom(this);
        if (!mine.isEmpty() && !phrases.contains(mine)) phrases.add(mine);
        body.addView(choices(phrases.toArray(new String[0]),
                Math.max(0, phrases.indexOf(Prefs.phrase(this))),
                i -> Prefs.setPhrase(this, phrases.get(i))));

        EditText typed = new EditText(this);
        typed.setHint("Type your own phrase");
        typed.setSingleLine(true);
        typed.setTextColor(Color.WHITE);
        typed.setHintTextColor(Color.GRAY);
        body.addView(typed);
        body.addView(button("Use my phrase", 16, PANEL, PURPLE, v -> {
            String phrase = Prefs.clean(typed.getText().toString());
            if (phrase.isEmpty()) { toast("Type a word first"); return; }
            Prefs.setCustom(this, phrase);
            Prefs.setPhrase(this, phrase);
            phraseSection(body);
        }), new LinearLayout.LayoutParams(-1, dp(48)));
        body.addView(note("Use real words. Short or common words can clip by accident."));
    }

    private RadioGroup choices(String[] labels, int chosen, java.util.function.IntConsumer pick) {
        RadioGroup group = new RadioGroup(this);
        for (int i = 0; i < labels.length; i++) {
            RadioButton r = new RadioButton(this);
            r.setId(i + 1);
            r.setText(labels[i]);
            r.setTextSize(16);
            r.setTextColor(Color.WHITE);
            group.addView(r);
        }
        group.check(chosen + 1);
        group.setOnCheckedChangeListener((g, id) -> pick.accept(id - 1));
        return group;
    }

    private TextView note(String s) {
        TextView t = text(s, 13);
        t.setAlpha(0.7f);
        t.setPadding(0, dp(6), 0, dp(6));
        return t;
    }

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

    private TextView text(String s, int size) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(Color.WHITE);
        return t;
    }

    private TextView button(String label, int size, int fill, int edge, View.OnClickListener l) {
        TextView t = text(label, size);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        t.setBackground(box(fill, edge));
        t.setOnClickListener(l);
        return t;
    }

    private void add(View v, int height) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(height));
        lp.setMargins(0, dp(10), 0, dp(4));
        panel.addView(v, lp);
    }

    private GradientDrawable box(int fill, int edge) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(18));
        d.setStroke(dp(2), edge);
        return d;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    /** Blue night sky with dark rocks, like the layout picture. */
    private static final class Mountains extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        Mountains(Activity a) { super(a); }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            c.drawColor(0xFF243A66);
            float[] ridge = {0, .17f, .1f, .11f, .2f, .16f, .3f, .05f, .48f, .09f,
                    .58f, .2f, .7f, .17f, .76f, .07f, .86f, .08f, .92f, .01f, 1, 0};
            Path p = new Path();
            p.moveTo(0, h);
            for (int i = 0; i < ridge.length; i += 2) p.lineTo(ridge[i] * w, ridge[i + 1] * h);
            p.lineTo(w, h);
            paint.setColor(0xFF161C34);
            c.drawPath(p, paint);
        }
    }
}
