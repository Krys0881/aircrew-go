package chat.aircrew.go;

import java.util.Arrays;

/**
 * Cuts the microphone's sound into sentences: when does he start, when has he finished (0.7.0). Fed with 32 ms frames
 * and how sure SpeechDetector is that each one is a voice.
 */
final class SpeechGate {
    interface Out {
        void started();
        /** pcm = the sentence with a little silence around it; ms = how long there was a voice; sure = 0-100 */
        void ended(short[] pcm, int ms, int sure);
        /** it was only a click or a cough */
        void dropped();
    }
    /** How hard it is to interrupt: nobody talks · the answer plays in a headset · on the loudspeaker · not at all */
    static final int FREE = 0, HEADSET = 1, SPEAKER = 2, CLOSED = 3;

    static final int MS = 32;
    private static final float VOICE = 0.5f, SILENCE = 0.35f;
    private static final int BEFORE = 14;                       // 450 ms from before it was clear that he speaks
    private static final int PAUSE = 24, PAUSE_LONG = 32;       // 770 ms of silence end a sentence, 1 s a long one
    private static final int LONG = 8000 / MS, MAX = 90_000 / MS;
    private static final int MIN_VOICE = 6;                     // under 190 ms of voice it was nothing
    private static final int TAIL = 8;                          // silence kept at the end
    /** While the loudspeaker plays, a voice must be about as loud as he usually is: what echo removal leaves of the agent is quieter. */
    private static final float QUIETER = 14;                    // dB

    private final Out out;
    private final short[][] ring = new short[BEFORE][];
    private final float[] sure = new float[BEFORE];
    private int seen;                                           // frames in the ring so far
    private boolean open;
    private short[] pcm = new short[SpeechDetector.RATE * 8];
    private int frames, voiced, quiet;
    private float sum, loud;
    private float usual = -30;                                  // how loud he speaks into this microphone (dB, 0 = the maximum)

    SpeechGate(Out out) { this.out = out; }

    /** The microphone is not listened to now: forget what came in. */
    void reset() {
        if (seen == 0 && !open) return;
        boolean cut = open;
        seen = 0; open = false; Arrays.fill(sure, 0);
        if (cut) out.dropped();
    }

    void frame(short[] f, float p, int guard) {
        if (!open) {
            ring[seen % BEFORE] = f.clone();
            sure[seen % BEFORE] = guard == SPEAKER && loudness(f) < usual - QUIETER ? 0 : p;
            seen++;
            if (!begins(guard)) return;
            open = true; frames = 0; voiced = 0; quiet = 0; sum = 0; loud = 0;
            for (int i = Math.max(0, seen - BEFORE); i < seen; i++) add(ring[i % BEFORE], sure[i % BEFORE]);
            quiet = 0;
            out.started();
            return;
        }
        add(f, p);
        if (quiet < (frames > LONG ? PAUSE_LONG : PAUSE) && frames < MAX) return;
        open = false; seen = 0; Arrays.fill(sure, 0);
        if (voiced < MIN_VOICE) { out.dropped(); return; }
        usual += 0.3f * (Math.max(-50, loud / voiced) - usual);
        int keep = frames - Math.max(0, quiet - TAIL);
        out.ended(Arrays.copyOf(pcm, keep * SpeechDetector.FRAME), voiced * MS, Math.round(100 * sum / voiced));
    }

    private boolean begins(int guard) {
        switch (guard) {
            case FREE: return count(6, VOICE) >= 4;             // 130 ms of voice
            case HEADSET: return count(9, 0.6f) >= 7;
            case SPEAKER: return count(12, 0.85f) >= 9;         // what is left of our own voice after echo removal is weak and broken
            default: return false;
        }
    }
    private int count(int last, float limit) {
        int n = 0;
        for (int i = Math.max(0, seen - last); i < seen; i++) if (sure[i % BEFORE] > limit) n++;
        return n;
    }
    private void add(short[] f, float p) {
        int at = frames * SpeechDetector.FRAME;
        if (at + SpeechDetector.FRAME > pcm.length) pcm = Arrays.copyOf(pcm, pcm.length * 2);
        System.arraycopy(f, 0, pcm, at, SpeechDetector.FRAME);
        frames++;
        if (p > VOICE) { voiced++; sum += p; loud += loudness(f); quiet = 0; }
        else if (p < SILENCE || quiet > 0) quiet++;
    }

    /** in dB: 0 = as loud as it gets, -90 = silence */
    static float loudness(short[] f) {
        double s = 0;
        for (short v : f) s += (double) v * v;
        return (float) (10 * Math.log10(s / f.length / (32768.0 * 32768.0) + 1e-9));
    }
}
