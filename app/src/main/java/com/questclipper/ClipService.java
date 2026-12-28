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
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;

/** Runs while you play: records screen and sound, listens for the phrase, saves clips. */
public class ClipService extends Service {
    static volatile boolean running;
    static final String SAVE = "com.questclipper.SAVE", STOP = "com.questclipper.STOP";

    private static final int FPS = 60, RATE = 48000, AUDIO_BPS = 192_000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private VirtualDisplay display;
    private MediaCodec video, audio;
    private volatile MediaFormat videoFormat, audioFormat;
    private AudioRecord game, mic;
    private RingStore ring;
    private ToneGenerator tone;
    private Cropper cropper;
    private volatile boolean active, saving;
    private Thread videoThread, audioThread, voiceThread;
    private final ArrayBlockingQueue<short[]> speech = new ArrayBlockingQueue<>(100);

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
        int bps = size == 720 ? 16_000_000 : size == 1080 ? 30_000_000 : 45_000_000;

        // Room for 2 minutes plus a margin so a save isn't overwritten.
        ring = new RingStore(new File(getCacheDir(), "replay.bin"),
                (long) (bps + AUDIO_BPS) / 8 * 165);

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
        // Tall clips take the middle of a wide picture, so there are no black bars.
        int sourceW = w, sourceH = h;
        if (tall) {
            sourceW = 2560;
            sourceH = 1440;
            cropper = new Cropper();
            surface = cropper.start(surface, sourceW, sourceH, w, h);
        }
        display = projection.createVirtualDisplay("clipper", sourceW, sourceH,
                getResources().getDisplayMetrics().densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null);

        active = true;
        videoThread = new Thread(() -> { while (active) drain(video, 0); });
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
        game = new AudioRecord.Builder().setAudioFormat(stereo)
                .setBufferSizeInBytes(RATE)
                .setAudioPlaybackCaptureConfig(cfg).build();
        mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, RATE);
        game.startRecording();
        mic.startRecording();
    }

    /** Mixes game sound with your voice, then encodes it. */
    private void audioLoop() {
        short[] g = new short[2048];
        short[] m = new short[1024];
        long frames = 0, startUs = System.nanoTime() / 1000;
        while (active) {
            int n = game.read(g, 0, g.length);
            if (n <= 0) continue;
            int got = Math.max(0, mic.read(m, 0, n / 2, AudioRecord.READ_NON_BLOCKING));
            for (int k = 0; k < got; k++) {
                for (int ch = 0; ch < 2; ch++) {
                    int mixed = g[k * 2 + ch] + m[k];
                    g[k * 2 + ch] = (short) Math.max(-32768, Math.min(32767, mixed));
                }
            }
            if (got > 0) speech.offer(java.util.Arrays.copyOf(m, got));
            int in = audio.dequeueInputBuffer(10_000);
            if (in >= 0) {
                ByteBuffer b = audio.getInputBuffer(in);
                b.clear();
                b.order(ByteOrder.nativeOrder()).asShortBuffer().put(g, 0, n);
                audio.queueInputBuffer(in, 0, n * 2, startUs + frames * 1_000_000 / RATE, 0);
            }
            frames += n / 2;
            drain(audio, 1);
        }
    }

    private void drain(MediaCodec codec, int track) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int out = codec.dequeueOutputBuffer(info, track == 0 ? 10_000 : 0);
        if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            if (track == 0) videoFormat = codec.getOutputFormat();
            else audioFormat = codec.getOutputFormat();
        } else if (out >= 0) {
            boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            if (info.size > 0 && !config) {
                ByteBuffer b = codec.getOutputBuffer(out);
                b.position(info.offset);
                b.limit(info.offset + info.size);
                try { ring.add(track, b, info.presentationTimeUs, info.flags); }
                catch (IOException e) { toast("Storage is full"); }
            }
            codec.releaseOutputBuffer(out, false);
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
        try (Recognizer rec = new Recognizer(model, RATE, words.toString())) {
            while (active && phrase.equals(Prefs.phrase(this))) {
                short[] s = speech.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (s == null) continue;
                // React to the words as they arrive instead of waiting for a pause.
                String said = rec.acceptWaveForm(s, s.length)
                        ? new JSONObject(rec.getResult()).optString("text")
                        : new JSONObject(rec.getPartialResult()).optString("partial");
                if ((" " + said + " ").contains(" " + phrase + " ")) {
                    save();
                    rec.reset();
                }
            }
        }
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
                toast("Clip saved");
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
                for (RingStore.Sample s : all) {
                    long t = s.ptsUs - first;
                    if (t < 0 || t <= last[s.track] || s.size > buf.capacity()) continue;
                    if (!ring.read(s, buf)) continue;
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
        for (Thread t : new Thread[]{videoThread, audioThread, voiceThread}) {
            try { if (t != null) t.join(1500); } catch (InterruptedException ignored) { }
        }
        if (display != null) display.release();
        if (projection != null) projection.stop();
        if (cropper != null) cropper.release();
        for (AudioRecord r : new AudioRecord[]{game, mic}) if (r != null) r.release();
        for (MediaCodec c : new MediaCodec[]{video, audio}) if (c != null) c.release();
        if (ring != null) ring.close();
        if (tone != null) tone.release();
        new File(getCacheDir(), "replay.bin").delete();
        super.onDestroy();
    }

    /** Draws the middle slice of the wide screen onto a tall video. */
    private static final class Cropper {
        private final HandlerThread thread = new HandlerThread("cropper");
        private Handler handler;
        private EGLDisplay egl;
        private EGLContext context;
        private EGLSurface target;
        private SurfaceTexture texture;
        private Surface input;

        Surface start(Surface out, int sourceW, int sourceH, int w, int h) throws Exception {
            thread.start();
            handler = new Handler(thread.getLooper());
            FutureTask<Surface> setup = new FutureTask<>(() -> setUp(out, sourceW, sourceH, w, h));
            handler.post(setup);
            return setup.get();
        }

        private Surface setUp(Surface out, int sourceW, int sourceH, int w, int h) {
            egl = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2];
            EGL14.eglInitialize(egl, version, 0, version, 1);
            int[] want = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    0x3142 /* recordable */, 1, EGL14.EGL_NONE};
            EGLConfig[] configs = new EGLConfig[1];
            EGL14.eglChooseConfig(egl, want, 0, configs, 0, 1, new int[1], 0);
            context = EGL14.eglCreateContext(egl, configs[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            target = EGL14.eglCreateWindowSurface(egl, configs[0], out,
                    new int[]{EGL14.EGL_NONE}, 0);
            if (!EGL14.eglMakeCurrent(egl, target, target, context)) {
                throw new IllegalStateException("tall video is not supported");
            }

            int program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER,
                    "attribute vec2 p; uniform mat4 m; uniform float keep; varying vec2 t;"
                    + "void main() { gl_Position = vec4(p, 0.0, 1.0);"
                    + "t = (m * vec4(p.x * keep * 0.5 + 0.5, p.y * 0.5 + 0.5, 0.0, 1.0)).xy; }"));
            GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER,
                    "#extension GL_OES_EGL_image_external : require\n"
                    + "precision mediump float; varying vec2 t; uniform samplerExternalOES s;"
                    + "void main() { gl_FragColor = texture2D(s, t); }"));
            GLES20.glLinkProgram(program);
            GLES20.glUseProgram(program);

            int[] id = new int[1];
            GLES20.glGenTextures(1, id, 0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id[0]);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);

            FloatBuffer corners = ByteBuffer.allocateDirect(32)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            corners.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
            int p = GLES20.glGetAttribLocation(program, "p");
            GLES20.glEnableVertexAttribArray(p);
            GLES20.glVertexAttribPointer(p, 2, GLES20.GL_FLOAT, false, 0, corners);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "keep"),
                    ((float) w / h) / ((float) sourceW / sourceH));
            int m = GLES20.glGetUniformLocation(program, "m");
            GLES20.glViewport(0, 0, w, h);

            float[] matrix = new float[16];
            texture = new SurfaceTexture(id[0]);
            texture.setDefaultBufferSize(sourceW, sourceH);
            texture.setOnFrameAvailableListener(t -> {
                t.updateTexImage();
                t.getTransformMatrix(matrix);
                GLES20.glUniformMatrix4fv(m, 1, false, matrix, 0);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                EGLExt.eglPresentationTimeANDROID(egl, target, t.getTimestamp());
                EGL14.eglSwapBuffers(egl, target);
            }, handler);
            input = new Surface(texture);
            return input;
        }

        private static int shader(int type, String code) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, code);
            GLES20.glCompileShader(s);
            return s;
        }

        void release() {
            if (handler == null) return;
            handler.post(() -> {
                if (texture != null) texture.release();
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
