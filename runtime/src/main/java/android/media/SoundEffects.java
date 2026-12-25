package android.media;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;

/**
 * The TV's own interface sounds: the soft tick a TV plays as the D-pad moves focus, and the click of OK (and Back).
 * They're the system's, not the app's, so they're made here rather than shipped: short tones shaped to sound like a
 * TV's, played at the TV's volume on a line of their own so they never wait behind a video's sound.
 * They're off unless COUCHSIDE_KEY_SOUNDS=1: an app that plays its own (Uplink does, through a SoundPool) would
 * otherwise be heard twice.
 */
final class SoundEffects {
    private static final int RATE = 48000;
    private static final boolean ON = "1".equals(System.getenv("COUCHSIDE_KEY_SOUNDS"));
    private static final short[] TICK = tone(1750f, 0.028f, 0.22f, 90f);
    private static final short[] CLICK = tone(1050f, 0.045f, 0.3f, 60f);
    private static final short[] BACK = tone(800f, 0.045f, 0.26f, 60f);
    private static final ExecutorService player = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "couchside-key-sounds");
        t.setDaemon(true);
        return t;
    });
    private static SourceDataLine line;

    private SoundEffects() {}

    static void play(int effect, float volume) {
        if (!ON) return;
        short[] sound;
        switch (effect) {
            case AudioManager.FX_FOCUS_NAVIGATION_UP: case AudioManager.FX_FOCUS_NAVIGATION_DOWN:
            case AudioManager.FX_FOCUS_NAVIGATION_LEFT: case AudioManager.FX_FOCUS_NAVIGATION_RIGHT:
            case AudioManager.FX_FOCUS_NAVIGATION_REPEAT_1: case AudioManager.FX_FOCUS_NAVIGATION_REPEAT_2:
            case AudioManager.FX_FOCUS_NAVIGATION_REPEAT_3: case AudioManager.FX_FOCUS_NAVIGATION_REPEAT_4:
                sound = TICK; break;
            case AudioManager.FX_BACK: sound = BACK; break;
            default: sound = CLICK;
        }
        float gain = AudioManager.level() * (volume < 0 ? 1f : Math.min(1f, volume));
        if (gain <= 0f) return;
        player.execute(() -> write(sound, gain));
    }

    private static void write(short[] sound, float gain) {
        try {
            if (line == null) {
                javax.sound.sampled.AudioFormat pcm = new javax.sound.sampled.AudioFormat(RATE, 16, 2, true, false);
                line = AudioSystem.getSourceDataLine(pcm);
                line.open(pcm, RATE / 10 * 4);
                line.start();
            }
            // A sound still playing from a key before is cut short, as a held key's ticks are on a TV.
            line.flush();
            byte[] out = new byte[sound.length * 4];
            for (int i = 0; i < sound.length; i++) {
                short s = (short) Math.round(sound[i] * gain);
                out[i * 4] = (byte) s; out[i * 4 + 1] = (byte) (s >> 8); out[i * 4 + 2] = (byte) s; out[i * 4 + 3] = (byte) (s >> 8);
            }
            line.write(out, 0, out.length);
        } catch (Exception | LinkageError e) {
            android.util.Log.w("CouchsideAudio", "Couldn't play a key sound", e);
        }
    }

    /** A sine at [freq] for [seconds], at [level] of full scale, with a 2 ms rise and an exponential fall of [decay] per second. */
    private static short[] tone(float freq, float seconds, float level, float decay) {
        int n = (int) (RATE * seconds);
        short[] s = new short[n];
        for (int i = 0; i < n; i++) {
            double t = (double) i / RATE;
            double env = Math.min(1.0, t / 0.002) * Math.exp(-decay * t) * Math.min(1.0, (n - i) / (RATE * 0.004));
            s[i] = (short) Math.round(Math.sin(2 * Math.PI * freq * t) * env * level * 32767);
        }
        return s;
    }
}
