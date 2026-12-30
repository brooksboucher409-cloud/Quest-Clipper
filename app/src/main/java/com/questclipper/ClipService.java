package com.questclipper;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.*;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.view.Surface;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;

/** Runs while you play: records screen and sound, listens for the phrase, saves clips. */
public class ClipService extends Service {
    static volatile boolean running;
    static final String SAVE = "com.questclipper.SAVE", STOP = "com.questclipper.STOP";

    private static final int FPS = 30, RATE = 48000, AUDIO_BPS = 192_000;
    private static final int CHUNK = 1024; // sound frames handled at a time (one AAC frame)
    /** New pictures per second the headset is really sending. */
    static volatile int fps;

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private VirtualDisplay display;
    private MediaCodec video, audio;
    private volatile MediaFormat videoFormat, audioFormat;
    private AudioRecord game, mic;
    private RingStore ring;
    private ToneGenerator tone;
        private volatile boolean active, saving;
    private Thread videoThread, audioThread, voiceThread;
    private final ArrayBlockingQueue<short[]> speech = new ArrayBlockingQueue<>(200);
    private final ArrayDeque<Long> soundTimes = new ArrayDeque<>();

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent i, int flags, int startId) {
        String action = i == null ? null : i.getAction();
        if (SAVE.equals(action)) { save(); return START_NOT_STICKY; }
        if (STOP.equals(action)) { stopSelf(); return START_NOT_STICKY; }
        if (i == null || running) return START_NOT_STICKY;
        try {
            goForeground();
            start(i.getIntExtra("code", Activity.RESULT_CANCELED), i.getParcelableExtra("data"));
            running = true;
            toast("Replay is on. Say \"" + Prefs.phrase(this) + "\"");
        } catch (Exception e) {
            toast("Could not start: " + e.getMessage());
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void goForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("rec", "Replay",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, ClipService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "rec")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Quest Clipper is recording")
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .build();
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                | (Build.VERSION.SDK_INT >= 30 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0));
    }

    private void start(int code, Intent data) throws Exception {
        projection = getSystemService(MediaProjectionManager.class).getMediaProjection(code, data);
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { stopSelf(); }
        }, main);

        int size = Prefs.size(this);
        boolean tall = Prefs.tall(this);
        int w = tall ? size : size * 16 / 9;
        int h = tall ? size * 16 / 9 : size;
        int bps = size == 720 ? 10_000_000 : 16_000_000;

        // Room for 2 minutes plus a margin so a save isn't overwritten.
        ring = new RingStore(new File(getCacheDir(), "replay.bin"),
                (long) (bps + AUDIO_BPS) / 8 * 180);

        // The simple path from the first version: the headset draws straight into the
        // video encoder, with no extra graphics step in between.
        MediaFormat vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        vf.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        vf.setInteger(MediaFormat.KEY_BIT_RATE, bps);
        vf.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        vf.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        vf.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000 / FPS);
        video = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        video.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface surface = video.createInputSurface();
        video.start();

        MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2);
        af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        af.setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BPS);
        af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
        audio = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        audio.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        audio.start();

        openAudio();
        display = projection.createVirtualDisplay("clipper", w, h,
                getResources().getDisplayMetrics().densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null);

        active = true;
        videoThread = new Thread(() -> { while (active) drain(video, 0, 10_000); });
        audioThread = new Thread(this::audioLoop);
        voiceThread = new Thread(this::voiceLoop);
        videoThread.start();
        audioThread.start();
        voiceThread.start();
    }

    private void openAudio() {
        AudioFormat stereo = new AudioFormat.Builder().setSampleRate(RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
        AudioPlaybackCaptureConfiguration cfg =
                new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();
        // One second of room each, so a busy game can't make us drop sound.
        game = new AudioRecord.Builder().setAudioFormat(stereo)
                .setBufferSizeInBytes(RATE * 4)
                .setAudioPlaybackCaptureConfig(cfg).build();
        mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, RATE * 2);
        game.startRecording();
        mic.startRecording();
    }

    /** Mixes game sound with your voice and stamps it with the time it really happened. */
    private void audioLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        short[] g = new short[CHUNK * 2];
        short[] m = new short[CHUNK];
        AudioTimestamp stamp = new AudioTimestamp();
        long framesRead = 0, next = -1;
        final long length = CHUNK * 1_000_000L / RATE;
        while (active) {
            if (game.read(g, 0, g.length) != g.length) continue;
            int got = Math.max(0, mic.read(m, 0, CHUNK));
            for (int k = 0; k < got; k++) {
                for (int ch = 0; ch < 2; ch++) {
                    int mixed = g[k * 2 + ch] + m[k];
                    g[k * 2 + ch] = (short) Math.max(-32768, Math.min(32767, mixed));
                }
            }
            if (got > 0) speech.offer(java.util.Arrays.copyOf(m, got));

            // Same clock as the picture.
            long now = System.nanoTime() / 1000;
            long heard = now - length;
            if (game.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC)
                    == AudioRecord.SUCCESS) {
                long t = stamp.nanoTime / 1000
                        - (stamp.framePosition - framesRead) * 1_000_000 / RATE;
                if (Math.abs(t - now) < 2_000_000) heard = t;
            }
            framesRead += CHUNK;
            long pts = next < 0 || heard - next > 40_000 ? heard : next + (heard - next) / 50;
            next = pts + length;

            int in = -1;
            while (active && in < 0) {
                in = audio.dequeueInputBuffer(5_000);
                if (in < 0) drain(audio, 1, 0);
            }
            if (in < 0) break;
            ByteBuffer b = audio.getInputBuffer(in);
            b.clear();
            b.order(ByteOrder.nativeOrder()).asShortBuffer().put(g);
            soundTimes.add(pts);
            audio.queueInputBuffer(in, 0, g.length * 2, pts, 0);
            drain(audio, 1, 0);
        }
    }

    private long clockGap, countFrom;
    private int count;

    /** Puts pictures on the sound's clock if needed, and counts frames per second. */
    private long videoTime(long pts) {
        long now = System.nanoTime() / 1000;
        if (Math.abs(now - (pts + clockGap)) > 1_000_000) clockGap = now - pts;
        count++;
        if (now - countFrom >= 2_000_000) {
            if (countFrom > 0) fps = (int) Math.round(count * 1e6 / (now - countFrom));
            countFrom = now;
            count = 0;
        }
        return pts + clockGap;
    }

    /** Moves everything the encoder has finished into the replay file. */
    private void drain(MediaCodec codec, int track, long waitUs) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        for (int out = codec.dequeueOutputBuffer(info, waitUs);
                out != MediaCodec.INFO_TRY_AGAIN_LATER;
                out = codec.dequeueOutputBuffer(info, 0)) {
            if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (track == 0) videoFormat = codec.getOutputFormat();
                else audioFormat = codec.getOutputFormat();
            } else if (out >= 0) {
                boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                if (info.size > 0 && !config) {
                    long pts = info.presentationTimeUs;
                    if (track == 1 && !soundTimes.isEmpty()) pts = soundTimes.poll();
                    if (track == 0) pts = videoTime(pts);
                    ByteBuffer b = codec.getOutputBuffer(out);
                    b.position(info.offset);
                    b.limit(info.offset + info.size);
                    try { ring.add(track, b, pts, info.flags); }
                    catch (IOException e) { toast("Storage is full"); }
                }
                codec.releaseOutputBuffer(out, false);
            }
        }
    }

    private void voiceLoop() {
        try {
            File dir = new File(getFilesDir(), "model");
            File done = new File(dir, ".ready");
            if (!done.exists()) { copyAssets("model", dir); done.createNewFile(); }
            try (Model model = new Model(dir.getAbsolutePath())) {
                while (active) listen(model, Prefs.phrase(this));
            }
        } catch (InterruptedException ignored) {
        } catch (Exception e) {
            toast("Voice commands unavailable. The Save button still works.");
        }
    }

    /** Listens until you pick a different phrase. */
    private void listen(Model model, String phrase) throws Exception {
        JSONArray words = new JSONArray();
        for (String w : Prefs.PHRASES) words.put(w);
        if (!java.util.Arrays.asList(Prefs.PHRASES).contains(phrase)) words.put(phrase);
        words.put("[unk]");
        ArrayDeque<short[]> recent = new ArrayDeque<>(); // the last 3 seconds you said
        int kept = 0, wait = -1;
        try (Recognizer rec = new Recognizer(model, RATE, words.toString())) {
            while (active && phrase.equals(Prefs.phrase(this))) {
                short[] s = speech.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (s == null) continue;
                recent.add(s);
                kept += s.length;
                while (kept > RATE * 3) kept -= recent.removeFirst().length;

                String said = rec.acceptWaveForm(s, s.length)
                        ? new JSONObject(rec.getResult()).optString("text")
                        : new JSONObject(rec.getPartialResult()).optString("partial");
                if (wait < 0) {
                    // Might be the phrase. Let the word finish before deciding.
                    if (has(said, phrase)) wait = RATE * 2 / 5;
                    continue;
                }
                wait -= s.length;
                if (wait >= 0) continue;
                if (reallySaid(model, phrase, recent)) save();
                rec.reset();
                recent.clear();
                kept = 0;
                wait = -1;
            }
        }
    }

    /**
     * Second opinion: listens again with the whole dictionary, so a word that only
     * sounds a bit like your phrase ("just" for "jarvis") is turned down.
     */
    private boolean reallySaid(Model model, String phrase, ArrayDeque<short[]> recent)
            throws Exception {
        try (Recognizer check = new Recognizer(model, RATE)) {
            check.setMaxAlternatives(8);
            for (short[] s : recent) {
                if (check.acceptWaveForm(s, s.length) && heard(check.getResult(), phrase)) {
                    return true;
                }
            }
            return heard(check.getFinalResult(), phrase);
        }
    }

    private static boolean heard(String json, String phrase) throws Exception {
        JSONObject o = new JSONObject(json);
        if (has(o.optString("text"), phrase)) return true;
        JSONArray all = o.optJSONArray("alternatives");
        for (int i = 0; all != null && i < all.length(); i++) {
            if (has(all.getJSONObject(i).optString("text"), phrase)) return true;
        }
        return false;
    }

    /** True only for whole words. */
    private static boolean has(String said, String phrase) {
        return (" " + said.trim() + " ").contains(" " + phrase + " ");
    }

    private void copyAssets(String path, File to) throws IOException {
        String[] children = getAssets().list(path);
        if (children != null && children.length > 0) {
            to.mkdirs();
            for (String c : children) copyAssets(path + "/" + c, new File(to, c));
            return;
        }
        try (InputStream in = getAssets().open(path); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
    }

    private synchronized void save() {
        if (!active || saving) return;
        saving = true;
        int seconds = Prefs.seconds(this);
        // Beep right away so you know it heard you; the file is written afterwards.
        if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 80);
        tone.startTone(ToneGenerator.TONE_PROP_ACK, 200);
        new Thread(() -> {
            try {
                write(seconds);
                toast(fps > 0 ? "Clip saved (" + fps + " fps)" : "Clip saved");
            } catch (Exception e) {
                toast("Could not save: " + e.getMessage());
            } finally {
                saving = false;
            }
        }).start();
    }

    private void write(int seconds) throws Exception {
        if (videoFormat == null || audioFormat == null) throw new IOException("still warming up");
        List<RingStore.Sample> all = ring.snapshot();
        if (all.isEmpty()) throw new IOException("nothing recorded yet");
        long from = all.get(all.size() - 1).ptsUs - seconds * 1_000_000L;

        // A video has to begin on a key frame.
        long first = -1;
        for (RingStore.Sample s : all) {
            if (s.track != 0 || (s.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0) continue;
            if (first < 0 || s.ptsUs <= from) first = s.ptsUs;
            if (s.ptsUs >= from) break;
        }
        if (first < 0) throw new IOException("nothing recorded yet");

        ContentValues v = new ContentValues();
        v.put(MediaStore.Video.Media.DISPLAY_NAME, "clip_" + System.currentTimeMillis() + ".mp4");
        v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        v.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/QuestClipper");
        v.put(MediaStore.Video.Media.IS_PENDING, 1);
        Uri uri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
        boolean ok = false;
        try (ParcelFileDescriptor fd = getContentResolver().openFileDescriptor(uri, "rw")) {
            MediaMuxer mux = new MediaMuxer(fd.getFileDescriptor(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            try {
                int[] tracks = {mux.addTrack(videoFormat), mux.addTrack(audioFormat)};
                mux.start();
                ByteBuffer buf = ByteBuffer.allocateDirect(4 * 1024 * 1024);
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                long[] last = {-1, -1};
                long offset = Prefs.offset(this) * 1000L;
                boolean broken = false;
                for (RingStore.Sample s : all) {
                    if (s.ptsUs < first) continue;
                    long t = s.ptsUs - first + (s.track == 1 ? offset : 0);
                    if (t < 0 || t <= last[s.track]) continue;
                    boolean key = (s.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    // A missing frame would smear the picture, so skip to the next full one.
                    if (s.track == 0 && key) broken = false;
                    if (s.track == 0 && broken) continue;
                    if (s.size > buf.capacity() || !ring.read(s, buf)) {
                        if (s.track == 0) broken = true;
                        continue;
                    }
                    info.set(0, s.size, t, s.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME);
                    mux.writeSampleData(tracks[s.track], buf, info);
                    last[s.track] = t;
                }
                mux.stop();
                ok = true;
            } finally {
                mux.release();
            }
        } finally {
            if (ok) {
                v.clear();
                v.put(MediaStore.Video.Media.IS_PENDING, 0);
                getContentResolver().update(uri, v, null, null);
            } else {
                getContentResolver().delete(uri, null, null);
            }
        }
    }

    private void toast(String s) {
        main.post(() -> Toast.makeText(getApplicationContext(), s, Toast.LENGTH_SHORT).show());
    }

    @Override public void onDestroy() {
        running = false;
        active = false;
        fps = 0;
        for (Thread t : new Thread[]{videoThread, audioThread, voiceThread}) {
            try { if (t != null) t.join(1500); } catch (InterruptedException ignored) { }
        }
        if (display != null) display.release();
        if (projection != null) projection.stop();
        for (AudioRecord r : new AudioRecord[]{game, mic}) if (r != null) r.release();
        for (MediaCodec c : new MediaCodec[]{video, audio}) if (c != null) c.release();
        if (ring != null) ring.close();
        if (tone != null) tone.release();
        new File(getCacheDir(), "replay.bin").delete();
        super.onDestroy();
    }
}
