package com.questclipper;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Fixed-size circular file of encoded frames, so long replays don't fill memory. */
final class RingStore {
    static final class Sample {
        final int track, size, flags;
        final long pos, ptsUs;
        Sample(int track, long pos, int size, long ptsUs, int flags) {
            this.track = track; this.pos = pos; this.size = size;
            this.ptsUs = ptsUs; this.flags = flags;
        }
    }

    private final RandomAccessFile file;
    private final FileChannel channel;
    private final long capacity;
    private long head; // total bytes ever written
    private final ArrayDeque<Sample> index = new ArrayDeque<>();

    RingStore(File f, long capacity) throws IOException {
        this.capacity = capacity;
        file = new RandomAccessFile(f, "rw");
        channel = file.getChannel();
    }

    synchronized void add(int track, ByteBuffer data, long ptsUs, int flags) throws IOException {
        int size = data.remaining();
        if (size > capacity) return;
        long offset = head % capacity;
        if (offset + size > capacity) head += capacity - offset; // don't split a frame
        long pos = head;
        long at = pos % capacity;
        while (data.hasRemaining()) at += channel.write(data, at);
        head += size;
        index.add(new Sample(track, pos, size, ptsUs, flags));
        while (!index.isEmpty() && head - index.peekFirst().pos > capacity) index.removeFirst();
    }

    synchronized List<Sample> snapshot() { return new ArrayList<>(index); }

    /** False if the frame has been overwritten since the snapshot. */
    synchronized boolean read(Sample s, ByteBuffer out) throws IOException {
        if (head - s.pos > capacity) return false;
        out.clear();
        out.limit(s.size);
        long at = s.pos % capacity;
        while (out.hasRemaining()) {
            int n = channel.read(out, at);
            if (n < 0) return false;
            at += n;
        }
        out.flip();
        return true;
    }

    synchronized void close() {
        try { file.close(); } catch (IOException ignored) { }
    }
}
