package android.media;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.sound.sampled.AudioFormat.Encoding;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;

/**
 * Short sounds an app loads once and plays on cue, as Android's SoundPool does: each pool mixes up to its maximum
 * number of streams onto one line of the PC's sound output, at the TV's volume. Sounds are decoded on load (WAV, or
 * anything else Java's sound system reads) and resampled to the line's 48 kHz stereo; a load reports back through
 * the load-complete listener on the main thread, as on Android.
 */
public class SoundPool {
    private static final int RATE = 48000;
    private static final int CHUNK = RATE / 200; // 5 ms of frames per mix

    public interface OnLoadCompleteListener { void onLoadComplete(SoundPool soundPool, int sampleId, int status); }

    public static class Builder {
        private int maxStreams = 1;
        public Builder setMaxStreams(int maxStreams) { this.maxStreams = Math.max(1, maxStreams); return this; }
        public Builder setAudioAttributes(AudioAttributes attributes) { return this; }
        public SoundPool build() { return new SoundPool(maxStreams, AudioManager.STREAM_MUSIC, 0); }
    }

    /** One playing sound. */
    private static final class Voice {
        final int stream;
        final float[] pcm; // interleaved stereo at RATE
        int at, loops;
        float left, right;
        boolean paused;
        Voice(int stream, float[] pcm, float left, float right, int loops) {
            this.stream = stream; this.pcm = pcm; this.left = left; this.right = right; this.loops = loops;
        }
    }

    private final int maxStreams;
    private final Map<Integer, float[]> sounds = new ConcurrentHashMap<>();
    private final List<Voice> voices = new ArrayList<>();
    private int nextSound = 1, nextStream = 1;
    private volatile OnLoadCompleteListener loaded;
    private volatile boolean released;
    private Thread mixer;

    @Deprecated
    public SoundPool(int maxStreams, int streamType, int srcQuality) { this.maxStreams = Math.max(1, maxStreams); }

    public void setOnLoadCompleteListener(OnLoadCompleteListener listener) { loaded = listener; }

    public int load(Context context, int resId, int priority) {
        try (InputStream in = context.getResources().openRawResource(resId)) {
            return add(in.readAllBytes(), "resource " + resId);
        } catch (Exception e) {
            return failed("resource " + resId, e);
        }
    }

    public int load(String path, int priority) {
        try (InputStream in = new FileInputStream(path)) {
            return add(in.readAllBytes(), path);
        } catch (Exception e) {
            return failed(path, e);
        }
    }

    public int load(android.content.res.AssetFileDescriptor afd, int priority) {
        try (InputStream in = afd.createInputStream()) {
            return add(in.readAllBytes(), "an asset");
        } catch (Exception e) {
            return failed("an asset", e);
        }
    }

    public int load(FileDescriptor fd, long offset, long length, int priority) {
        try (FileInputStream in = new FileInputStream(fd)) {
            in.getChannel().position(offset);
            return add(in.readNBytes((int) length), "a file");
        } catch (Exception e) {
            return failed("a file", e);
        }
    }

    private synchronized int add(byte[] bytes, String what) throws Exception {
        float[] pcm = decode(bytes);
        int id = nextSound++;
        sounds.put(id, pcm);
        report(id, 0);
        return id;
    }

    private synchronized int failed(String what, Exception e) {
        android.util.Log.w("CouchsideAudio", "SoundPool couldn't load " + what, e);
        int id = nextSound++;
        report(id, 1);
        return id;
    }

    private void report(int id, int status) {
        OnLoadCompleteListener l = loaded;
        if (l != null) new Handler(Looper.getMainLooper()).post(() -> l.onLoadComplete(this, id, status));
    }

    /** The sound as interleaved stereo floats at RATE. */
    private static float[] decode(byte[] bytes) throws Exception {
        try (AudioInputStream source = AudioSystem.getAudioInputStream(new BufferedInputStream(new ByteArrayInputStream(bytes)))) {
            javax.sound.sampled.AudioFormat f = source.getFormat();
            int channels = Math.max(1, f.getChannels());
            javax.sound.sampled.AudioFormat pcm16 = new javax.sound.sampled.AudioFormat(Encoding.PCM_SIGNED, f.getSampleRate(), 16, channels, channels * 2, f.getSampleRate(), false);
            byte[] raw;
            try (AudioInputStream in = AudioSystem.getAudioInputStream(pcm16, source)) { raw = in.readAllBytes(); }
            int frames = raw.length / (channels * 2);
            double step = f.getSampleRate() / RATE;
            int outFrames = (int) Math.floor((frames - 1) / step) + 1;
            float[] out = new float[Math.max(0, outFrames) * 2];
            for (int i = 0; i < outFrames; i++) {
                double pos = i * step;
                int a = (int) pos, b = Math.min(frames - 1, a + 1);
                float t = (float) (pos - a);
                for (int c = 0; c < 2; c++) {
                    int ch = Math.min(c, channels - 1);
                    float va = sample(raw, (a * channels + ch) * 2), vb = sample(raw, (b * channels + ch) * 2);
                    out[i * 2 + c] = va + (vb - va) * t;
                }
            }
            return out;
        }
    }

    private static float sample(byte[] raw, int at) { return (short) ((raw[at] & 0xff) | (raw[at + 1] << 8)) / 32768f; }

    public final int play(int soundID, float leftVolume, float rightVolume, int priority, int loop, float rate) {
        float[] pcm = sounds.get(soundID);
        if (pcm == null || released) return 0;
        synchronized (voices) {
            if (voices.size() >= maxStreams) voices.remove(0); // the oldest gives way, as on Android
            int stream = nextStream++;
            voices.add(new Voice(stream, pcm, clamp(leftVolume), clamp(rightVolume), loop));
            startMixer();
            voices.notifyAll();
            return stream;
        }
    }

    private static float clamp(float v) { return Math.max(0f, Math.min(1f, v)); }

    private Voice voice(int stream) {
        for (Voice v : voices) if (v.stream == stream) return v;
        return null;
    }

    public final void pause(int streamID) { synchronized (voices) { Voice v = voice(streamID); if (v != null) v.paused = true; } }
    public final void resume(int streamID) { synchronized (voices) { Voice v = voice(streamID); if (v != null) { v.paused = false; voices.notifyAll(); } } }
    public final void stop(int streamID) { synchronized (voices) { voices.removeIf(v -> v.stream == streamID); } }
    public final void setVolume(int streamID, float leftVolume, float rightVolume) {
        synchronized (voices) { Voice v = voice(streamID); if (v != null) { v.left = clamp(leftVolume); v.right = clamp(rightVolume); } }
    }
    public void setVolume(int streamID, float volume) { setVolume(streamID, volume, volume); }
    public final void setPriority(int streamID, int priority) {}
    public final void setLoop(int streamID, int loop) { synchronized (voices) { Voice v = voice(streamID); if (v != null) v.loops = loop; } }
    public final void setRate(int streamID, float rate) {}
    public final void autoPause() { synchronized (voices) { for (Voice v : voices) v.paused = true; } }
    public final void autoResume() { synchronized (voices) { for (Voice v : voices) v.paused = false; voices.notifyAll(); } }
    public final boolean unload(int soundID) {
        float[] pcm = sounds.remove(soundID);
        if (pcm != null) synchronized (voices) { voices.removeIf(v -> v.pcm == pcm); }
        return pcm != null;
    }

    public final void release() {
        released = true;
        sounds.clear();
        synchronized (voices) { voices.clear(); voices.notifyAll(); }
    }

    private void startMixer() {
        if (mixer != null) return;
        mixer = new Thread(this::mix, "couchside-soundpool");
        mixer.setDaemon(true);
        mixer.start();
    }

    /** Mixes the playing voices onto the line in 5 ms chunks, and lets the line drain and wait while nothing plays. */
    private void mix() {
        SourceDataLine line = null;
        try {
            javax.sound.sampled.AudioFormat pcm = new javax.sound.sampled.AudioFormat(RATE, 16, 2, true, false);
            line = AudioSystem.getSourceDataLine(pcm);
            line.open(pcm, CHUNK * 4 * 8);
            line.start();
            float[] sum = new float[CHUNK * 2];
            byte[] out = new byte[CHUNK * 4];
            while (!released) {
                synchronized (voices) {
                    while (!released && voices.stream().allMatch(v -> v.paused)) voices.wait();
                    if (released) break;
                    java.util.Arrays.fill(sum, 0f);
                    for (java.util.Iterator<Voice> it = voices.iterator(); it.hasNext(); ) {
                        Voice v = it.next();
                        if (v.paused) continue;
                        for (int i = 0; i < CHUNK; i++) {
                            if (v.at >= v.pcm.length) {
                                if (v.loops == 0) break;
                                if (v.loops > 0) v.loops--;
                                v.at = 0;
                            }
                            sum[i * 2] += v.pcm[v.at] * v.left;
                            sum[i * 2 + 1] += v.pcm[v.at + 1] * v.right;
                            v.at += 2;
                        }
                        if (v.at >= v.pcm.length && v.loops == 0) it.remove();
                    }
                }
                float gain = AudioManager.level();
                for (int i = 0; i < sum.length; i++) {
                    int s = Math.round(Math.max(-1f, Math.min(1f, sum[i] * gain)) * 32767f);
                    out[i * 2] = (byte) s;
                    out[i * 2 + 1] = (byte) (s >> 8);
                }
                line.write(out, 0, out.length);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception | LinkageError e) {
            android.util.Log.e("CouchsideAudio", "The PC's sound output wouldn't open for a SoundPool", e);
        } finally {
            if (line != null) { line.drain(); line.close(); }
        }
    }
}
