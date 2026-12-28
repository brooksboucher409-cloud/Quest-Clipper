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
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.*;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.opengl.*;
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
import java.nio.FloatBuffer;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;

/** Runs while you play: records screen and sound, listens for the phrase, saves clips. */
public class ClipService extends Service {
    static volatile boolean running;
    static final String SAVE = "com.questclipper.SAVE", STOP = "com.questclipper.STOP";

    private static final int FPS = 60, RATE = 48000, AUDIO_BPS = 192_000;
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
    private Screen screen;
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
        int view = Prefs.view(this);
        int w = tall ? size : size * 16 / 9;
        int h = tall ? size * 16 / 9 : size;
        int bps = size == 720 ? 14_000_000 : size == 1080 ? 24_000_000 : 35_000_000;

        // Room for 2 minutes plus a margin so a save isn't overwritten.
        ring = new RingStore(new File(getCacheDir(), "replay.bin"),
                (long) (bps + AUDIO_BPS) / 8 * 180);

        video = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            video.configure(videoSettings(w, h, bps, true), null, null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (Exception e) {
            video.reset();
            video.configure(videoSettings(w, h, bps, false), null, null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE);
        }
        Surface surface = video.createInputSurface();
        video.start();

        MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2);
        af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        af.setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BPS);
        af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
        audio = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        audio.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        audio.start();

        // What we ask the headset for. The picture is then fitted into the video.
        int sourceW = size * 16 / 9, sourceH = size;
        if (view == 1) {
            sourceW = sourceH = size * 4 / 3;
        } else if (view == 2 && tall) {
            sourceW = 2560;
            sourceH = 1440;
        }
        screen = new Screen();
        Surface input = screen.start(surface, sourceW, sourceH, w, h, view == 2);

        openAudio();
        display = projection.createVirtualDisplay("clipper", sourceW, sourceH,
                getResources().getDisplayMetrics().densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, input, null, null);

        active = true;
        videoThread = new Thread(() -> { while (active) drain(video, 0, 10_000); });
        audioThread = new Thread(this::audioLoop);
        voiceThread = new Thread(this::voiceLoop);
        videoThread.start();
        audioThread.start();
        voiceThread.start();
    }

    private static MediaFormat videoSettings(int w, int h, int bps, boolean best) {
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bps);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        if (best) {
            f.setInteger(MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
            f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel52);
            f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
            f.setInteger(MediaFormat.KEY_PRIORITY, 0); // real time
            f.setInteger(MediaFormat.KEY_OPERATING_RATE, 90);
        }
        return f;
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
        if (screen != null) screen.release();
        for (AudioRecord r : new AudioRecord[]{game, mic}) if (r != null) r.release();
        for (MediaCodec c : new MediaCodec[]{video, audio}) if (c != null) c.release();
        if (ring != null) ring.close();
        if (tone != null) tone.release();
        new File(getCacheDir(), "replay.bin").delete();
        super.onDestroy();
    }

    /**
     * Takes each picture from the headset, fits it into the video and stamps it with
     * the same clock as the sound.
     */
    private final class Screen {
        private final HandlerThread thread =
                new HandlerThread("screen", android.os.Process.THREAD_PRIORITY_DISPLAY);
        private Handler handler;
        private EGLDisplay egl;
        private EGLContext context;
        private EGLSurface target;
        private SurfaceTexture texture;
        private Surface input;

        private int picture, soft, sharp, blurTexture, blurBuffer;
        private int sourceW, sourceH, w, h;
        private boolean fill, started;
        private final float[] matrix = new float[16];
        private long offset = Long.MIN_VALUE, lastPts, lastDraw, due, countFrom;
        private int count, failures;
        private static final int SMALL = 160;

        private final Runnable still = new Runnable() {
            @Override public void run() {
                // Nothing moved for a moment: repeat the picture so the video keeps going.
                long now = System.nanoTime() / 1000;
                if (started && now - lastDraw > 100_000) {
                    draw(now);
                    fps = 0;
                }
                handler.postDelayed(this, 50);
            }
        };

        Surface start(Surface out, int sw, int sh, int width, int height, boolean crop)
                throws Exception {
            sourceW = sw; sourceH = sh; w = width; h = height; fill = crop;
            thread.start();
            handler = new Handler(thread.getLooper());
            FutureTask<Surface> setup = new FutureTask<>(() -> setUp(out));
            handler.post(setup);
            return setup.get();
        }

        private Surface setUp(Surface out) {
            egl = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2];
            EGL14.eglInitialize(egl, version, 0, version, 1);
            int[] want = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    0x3142 /* recordable */, 1, EGL14.EGL_NONE};
            EGLConfig[] configs = new EGLConfig[1];
            EGL14.eglChooseConfig(egl, want, 0, configs, 0, 1, new int[1], 0);
            // Ask for a high GPU priority so a heavy game doesn't starve the recording.
            context = EGL14.eglCreateContext(egl, configs[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                            0x3100, 0x3101, EGL14.EGL_NONE}, 0);
            if (context == null || EGL14.EGL_NO_CONTEXT.equals(context)) {
                context = EGL14.eglCreateContext(egl, configs[0], EGL14.EGL_NO_CONTEXT,
                        new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            }
            target = EGL14.eglCreateWindowSurface(egl, configs[0], out,
                    new int[]{EGL14.EGL_NONE}, 0);
            if (!EGL14.eglMakeCurrent(egl, target, target, context)) {
                throw new IllegalStateException("this video size is not supported");
            }

            String vertex = "attribute vec2 p; uniform mat4 m; uniform vec2 keep;"
                    + "varying vec2 t; void main() { gl_Position = vec4(p, 0.0, 1.0);"
                    + "t = (m * vec4(p * keep * 0.5 + 0.5, 0.0, 1.0)).xy; }";
            String head = "#extension GL_OES_EGL_image_external : require\n"
                    + "precision mediump float; varying vec2 t; uniform samplerExternalOES s;";
            picture = program(vertex, head
                    + "void main() { gl_FragColor = texture2D(s, t); }");
            // A dim, blurred copy that fills the space around the picture.
            soft = program(vertex, head
                    + "void main() { vec3 c = vec3(0.0);"
                    + "for (int x = -2; x <= 2; x++) for (int y = -2; y <= 2; y++)"
                    + "c += texture2D(s, t + vec2(float(x), float(y)) * 0.012).rgb;"
                    + "gl_FragColor = vec4(c / 25.0 * 0.4, 1.0); }");
            sharp = program(vertex, "precision mediump float; varying vec2 t;"
                    + "uniform sampler2D s; void main() { gl_FragColor = texture2D(s, t); }");

            int[] id = new int[2];
            GLES20.glGenTextures(2, id, 0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id[0]);
            smooth(GLES11Ext.GL_TEXTURE_EXTERNAL_OES);
            blurTexture = id[1];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, blurTexture);
            smooth(GLES20.GL_TEXTURE_2D);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, SMALL, SMALL, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            int[] fb = new int[1];
            GLES20.glGenFramebuffers(1, fb, 0);
            blurBuffer = fb[0];
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurBuffer);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, blurTexture, 0);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);

            FloatBuffer corners = ByteBuffer.allocateDirect(32)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            corners.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
            GLES20.glEnableVertexAttribArray(0);
            GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, corners);

            texture = new SurfaceTexture(id[0]);
            texture.setDefaultBufferSize(sourceW, sourceH);
            texture.setOnFrameAvailableListener(t -> frame(), handler);
            input = new Surface(texture);
            handler.post(still);
            return input;
        }

        private void frame() {
            if (!active && started) return;
            texture.updateTexImage();
            texture.getTransformMatrix(matrix);
            started = true;
            long now = System.nanoTime() / 1000;
            // Keep the headset's own even spacing, but on the same clock as the sound.
            long source = texture.getTimestamp() / 1000;
            long gap = now - source;
            if (offset == Long.MIN_VALUE || Math.abs(gap - offset) > 100_000) offset = gap;
            else offset += (gap - offset) / 50;
            long pts = source > 0 ? source + offset : now;

            count++;
            if (now - countFrom >= 2_000_000) {
                if (countFrom > 0) fps = (int) Math.round(count * 1e6 / (now - countFrom));
                countFrom = now;
                count = 0;
            }
            // Up to 72 a second; anything faster is more than the encoder should carry.
            long step = 1_000_000 / 72;
            if (pts < due - 2_000) return;
            due = Math.max(due + step, pts);
            draw(pts);
        }

        private void draw(long pts) {
            pts = Math.max(pts, lastPts + 1000);
            lastPts = pts;
            lastDraw = System.nanoTime() / 1000;
            float shape = (float) w / h, sourceShape = (float) sourceW / sourceH;
            // Part of the source that fills the whole video without stretching.
            float kx = Math.min(1, shape / sourceShape), ky = Math.min(1, sourceShape / shape);
            if (fill) {
                pass(picture, 0, 0, w, h, kx, ky, false);
            } else {
                float scale = Math.min((float) w / sourceW, (float) h / sourceH);
                int vw = Math.round(sourceW * scale), vh = Math.round(sourceH * scale);
                if (w - vw > 2 || h - vh > 2) {
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurBuffer);
                    pass(soft, 0, 0, SMALL, SMALL, kx, ky, false);
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, blurTexture);
                    pass(sharp, 0, 0, w, h, 1, 1, true);
                }
                pass(picture, (w - vw) / 2, (h - vh) / 2, vw, vh, 1, 1, false);
            }
            EGLExt.eglPresentationTimeANDROID(egl, target, pts * 1000);
            if (EGL14.eglSwapBuffers(egl, target)) {
                failures = 0;
            } else if (++failures == 30) {
                toast("Recording hit a problem. Tap Stop replay, then Start.");
            }
        }

        private final float[] plain = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};

        private void pass(int program, int x, int y, int vw, int vh, float kx, float ky,
                boolean flat) {
            GLES20.glUseProgram(program);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "m"), 1, false,
                    flat ? plain : matrix, 0);
            GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "keep"), kx, ky);
            GLES20.glViewport(x, y, vw, vh);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        }

        private void smooth(int kind) {
            GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }

        private int program(String vertex, String fragment) {
            int program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, vertex));
            GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, fragment));
            GLES20.glBindAttribLocation(program, 0, "p");
            GLES20.glLinkProgram(program);
            return program;
        }

        private int shader(int type, String code) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, code);
            GLES20.glCompileShader(s);
            return s;
        }

        void release() {
            if (handler == null) return;
            handler.post(() -> {
                handler.removeCallbacks(still);
                started = false;
                if (texture != null) {
                    texture.setOnFrameAvailableListener(null);
                    texture.release();
                }
                if (input != null) input.release();
                if (egl != null) {
                    EGL14.eglMakeCurrent(egl, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_CONTEXT);
                    if (target != null) EGL14.eglDestroySurface(egl, target);
                    if (context != null) EGL14.eglDestroyContext(egl, context);
                }
            });
            thread.quitSafely();
            try { thread.join(1500); } catch (InterruptedException ignored) { }
        }
    }
}
