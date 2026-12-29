package cn.gtnh.chronicle.director;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Render-thread-owned, deterministic stereo mixer. This is not a replacement for
 * the client's native audio engine; its inputs are actual chosen sound assets and
 * voice state supplied by the capture bridge. No audio devices or wall clock.
 */
final class OfflineSoundMix implements Closeable {
    static final int SAMPLE_RATE = 48_000;
    private static final int BYTES_PER_FRAME = 4;
    private static final double HEADROOM = 0.875;
    private static final long MAX_DATA_BYTES = 0xffff_ffffL - 36;

    static final class Pcm {
        private final short[] samples;
        final int frames;

        Pcm(short[] stereoInterleavedAt48k) {
            if (stereoInterleavedAt48k == null || stereoInterleavedAt48k.length == 0
                    || (stereoInterleavedAt48k.length & 1) != 0) {
                throw new IllegalArgumentException("Expected nonempty stereo PCM at 48000 Hz");
            }
            samples = stereoInterleavedAt48k.clone();
            frames = samples.length / 2;
        }
    }

    private static final class Voice {
        final Pcm pcm;
        final boolean looping;
        double position, gain, pitch = 1.0, x, y, z, radius = 16.0;
        boolean positional;
        // Anchor phase to the frame's sample grid, not to each event boundary.
        // Segmenting an unchanged voice cannot change its interpolation phase.
        int anchorFrame = -1, anchorSample;
        double anchorPosition, anchorStep;

        Voice(Pcm pcm, boolean looping) {
            this.pcm = pcm;
            this.looping = looping;
        }
    }

    private final FileChannel file;
    private final int fps;
    private final Map<Object, Voice> voices = new LinkedHashMap<>();
    private final ByteBuffer out;
    private final double[] left, right;
    private boolean closed, frameOpen;
    private int frameCount, frameCursor;
    private long frameEnd;
    private double frameStep, camX, camY, camZ, camRightX, camRightY, camRightZ;
    private int frames, peakSample, maxVoices;
    private long sampleFrames, clippedSamples, eventsStarted;

    OfflineSoundMix(Path newWav, int fps) throws IOException {
        if (fps < 1 || fps > 240) throw new IllegalArgumentException("Unsupported sample clock");
        this.fps = fps;
        int capacity = (SAMPLE_RATE + fps - 1) / fps;
        out = ByteBuffer.allocate(capacity * BYTES_PER_FRAME).order(ByteOrder.LITTLE_ENDIAN);
        left = new double[capacity];
        right = new double[capacity];
        file = FileChannel.open(newWav, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try {
            writeFully(header(0));
        } catch (IOException | RuntimeException e) {
            try { file.close(); } catch (IOException closeFailure) { e.addSuppressed(closeFailure); }
            throw e;
        }
    }

    int frames() { return frames; }
    long sampleFrames() { return sampleFrames; }
    int peakSample() { return peakSample; }
    long clippedSamples() { return clippedSamples; }
    long eventsStarted() { return eventsStarted; }
    int maxVoices() { return maxVoices; }
    Set<Object> liveKeys() { return new LinkedHashSet<>(voices.keySet()); }

    void play(Object key, Pcm pcm, boolean looping) {
        ensureOpen();
        if (key == null || pcm == null) throw new IllegalArgumentException("Missing sound voice");
        voices.put(key, new Voice(pcm, looping));
        eventsStarted++;
        maxVoices = Math.max(maxVoices, voices.size());
    }

    /** gain includes the caller's chosen resource, category, master and per-source volumes. */
    void voice(Object key, double gain, double pitch, double x, double y, double z,
               double radius, boolean positional) {
        ensureOpen();
        if (!Double.isFinite(gain) || gain < 0 || gain > 1
                || !Double.isFinite(pitch) || pitch <= 0 || pitch > 16
                || !finite(x, y, z) || !Double.isFinite(radius) || radius <= 0) {
            throw new IllegalArgumentException("Invalid sound source state");
        }
        Voice v = voices.get(key);
        if (v == null) return;
        v.gain = gain;
        v.pitch = pitch;
        v.x = x;
        v.y = y;
        v.z = z;
        v.radius = radius;
        v.positional = positional;
    }

    void stop(Object key) {
        ensureOpen();
        voices.remove(key);
    }

    void clear() {
        ensureOpen();
        voices.clear();
    }

    boolean playing(Object key) { return voices.containsKey(key); }

    /**
     * Source interval is the mapped replay timestamp range for the output frame,
     * in milliseconds; it is deliberately independent of GPU render duration.
     * Faster/slower source clocks resample active sounds at the corresponding rate.
     * A held source timestamp emits silence and does not age any sound.
     */
    void frame(int zeroBased, double sourceMsStart, double sourceMsEnd,
               double cx, double cy, double cz,
               double rightX, double rightY, double rightZ) throws IOException {
        beginFrame(zeroBased, sourceMsStart, sourceMsEnd, cx, cy, cz, rightX, rightY, rightZ);
        endFrame();
    }

    /**
     * Open one output frame. A caller can advance to event boundaries before
     * changing voice state, so a transient sound that starts and stops within
     * one video frame still contributes its appropriate PCM duration.
     */
    void beginFrame(int zeroBased, double sourceMsStart, double sourceMsEnd,
                    double cx, double cy, double cz,
                    double rightX, double rightY, double rightZ) throws IOException {
        ensureOpen();
        if (frameOpen) throw new IllegalStateException("Previous audio frame is still open");
        if (zeroBased != frames) throw new IllegalArgumentException("Nonconsecutive audio frame");
        double elapsed = sourceMsEnd - sourceMsStart;
        if (!Double.isFinite(sourceMsStart) || !Double.isFinite(sourceMsEnd)
                || sourceMsStart < 0 || !Double.isFinite(elapsed) || elapsed < 0) {
            throw new IllegalArgumentException("Invalid source clock");
        }
        long next = ((long) zeroBased + 1) * SAMPLE_RATE / fps;
        if (next * BYTES_PER_FRAME > MAX_DATA_BYTES) throw new IOException("WAV exceeds RIFF capacity");
        int count = (int) (next - sampleFrames);
        if (!finite(cx, cy, cz) || !finite(rightX, rightY, rightZ)) {
            throw new IllegalArgumentException("Invalid listener pose");
        }
        double norm = Math.hypot(Math.hypot(rightX, rightY), rightZ);
        if (norm <= 0 || !Double.isFinite(norm)) throw new IllegalArgumentException("Invalid listener right vector");
        double step = (elapsed * (SAMPLE_RATE / 1000.0)) / count;
        if (!Double.isFinite(step)) throw new IllegalArgumentException("Source rate overflow");

        Arrays.fill(left, 0, count, 0);
        Arrays.fill(right, 0, count, 0);
        frameEnd = next;
        frameCount = count;
        frameCursor = 0;
        frameStep = step;
        camX = cx;
        camY = cy;
        camZ = cz;
        camRightX = rightX / norm;
        camRightY = rightY / norm;
        camRightZ = rightZ / norm;
        frameOpen = true;
    }

    /**
     * Mix only the not-yet-rendered samples preceding this fraction of the
     * open frame. Fractions outside the interval are clipped; same-sample or
     * earlier events act at the current cursor (never rewrite emitted samples).
     */
    void advanceTo(double fraction) {
        requireFrame();
        if (!Double.isFinite(fraction)) throw new IllegalArgumentException("Invalid audio event position");
        int target = (int) Math.floor(clamp(fraction, 0, 1) * frameCount);
        if (target <= frameCursor) return;
        if (frameStep > 0) {
            Iterator<Voice> iterator = voices.values().iterator();
            while (iterator.hasNext()) {
                Voice v = iterator.next();
                double step = frameStep * v.pitch;
                if (!Double.isFinite(step)) throw new IllegalArgumentException("Source rate overflow");
                if (v.anchorFrame != frames || Double.compare(v.anchorStep, step) != 0) {
                    v.anchorFrame = frames;
                    v.anchorSample = frameCursor;
                    v.anchorPosition = v.position;
                    v.anchorStep = step;
                }
                double gLeft = v.gain, gRight = v.gain;
                if (v.positional) {
                    double dx = v.x - camX, dy = v.y - camY, dz = v.z - camZ;
                    double distance = Math.hypot(Math.hypot(dx, dy), dz);
                    double attenuation = Math.max(0, 1 - distance / v.radius);
                    double pan = 0;
                    if (attenuation > 0 && distance > 1e-9) {
                        pan = clamp(dx / distance * camRightX + dy / distance * camRightY + dz / distance * camRightZ, -1, 1);
                    }
                    // Equal-power panning, hard left/right at pan endpoints.
                    gLeft *= attenuation * Math.sqrt((1 - pan) * 0.5);
                    gRight *= attenuation * Math.sqrt((1 + pan) * 0.5);
                }
                double end = v.anchorPosition + (target - v.anchorSample) * step;
                if (!Double.isFinite(end)) throw new IllegalArgumentException("Source position overflow");
                if (gLeft != 0 || gRight != 0) {
                    Pcm pcm = v.pcm;
                    for (int i = frameCursor; i < target; i++) {
                        double at = v.anchorPosition + (i - v.anchorSample) * step;
                        if (v.looping) {
                            at %= pcm.frames;
                        } else if (at >= pcm.frames) {
                            break;
                        }
                        int a = (int) at;
                        int b = a + 1;
                        double f = at - a;
                        int offset = a * 2;
                        int tail = b == pcm.frames ? (v.looping ? 0 : -1) : b * 2;
                        double l = pcm.samples[offset] * (1 - f)
                                + (tail < 0 ? 0 : pcm.samples[tail]) * f;
                        double r = pcm.samples[offset + 1] * (1 - f)
                                + (tail < 0 ? 0 : pcm.samples[tail + 1]) * f;
                        if (v.positional) {
                            double mono = (l + r) * 0.5;
                            left[i] += mono * gLeft;
                            right[i] += mono * gRight;
                        } else {
                            left[i] += l * gLeft;
                            right[i] += r * gRight;
                        }
                    }
                }
                if (v.looping) {
                    v.position = end % v.pcm.frames;
                } else if (end >= v.pcm.frames) {
                    iterator.remove();
                } else {
                    v.position = end;
                }
            }
        }
        // A frozen source clock produces silence and does not age active sounds.
        frameCursor = target;
    }

    /** Render the remaining samples, then quantize/commit the frame exactly once. */
    void endFrame() throws IOException {
        requireFrame();
        advanceTo(1);
        out.clear();
        for (int i = 0; i < frameCount; i++) {
            out.putShort(quantize(left[i])).putShort(quantize(right[i]));
        }
        out.flip();
        writeFully(out);
        sampleFrames = frameEnd;
        frames++;
        frameOpen = false;
    }

    private void requireFrame() {
        ensureOpen();
        if (!frameOpen) throw new IllegalStateException("No audio frame is open");
    }

    private static boolean finite(double x, double y, double z) {
        return Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z);
    }

    private static double clamp(double n, double min, double max) {
        return Math.max(min, Math.min(max, n));
    }

    private short quantize(double input) {
        double scaled = input * HEADROOM;
        if (scaled > Short.MAX_VALUE || scaled < Short.MIN_VALUE) clippedSamples++;
        int n = (int) Math.round(clamp(scaled, Short.MIN_VALUE, Short.MAX_VALUE));
        peakSample = Math.max(peakSample, Math.abs(n));
        return (short) n;
    }

    private static ByteBuffer header(long dataLength) {
        ByteBuffer b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        ascii(b, "RIFF");
        b.putInt((int) (36 + dataLength));
        ascii(b, "WAVE");
        ascii(b, "fmt ");
        b.putInt(16).putShort((short) 1).putShort((short) 2);
        b.putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * BYTES_PER_FRAME);
        b.putShort((short) BYTES_PER_FRAME).putShort((short) 16);
        ascii(b, "data");
        b.putInt((int) dataLength);
        b.flip();
        return b;
    }

    private static void ascii(ByteBuffer b, String fourcc) {
        for (int i = 0; i < fourcc.length(); i++) b.put((byte) fourcc.charAt(i));
    }

    private void writeFully(ByteBuffer b) throws IOException {
        while (b.hasRemaining()) {
            if (file.write(b) <= 0) throw new IOException("WAV write made no progress");
        }
    }

    private void ensureOpen() {
        if (closed) throw new IllegalStateException("Sound mixer already closed");
    }

    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        voices.clear();
        try (FileChannel f = file) {
            f.position(0);
            writeFully(header(sampleFrames * BYTES_PER_FRAME));
            f.force(true);
        }
    }
}
