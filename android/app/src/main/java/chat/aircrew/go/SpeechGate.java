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
        /** He has just stopped, maybe only to breathe. pcm = what ended() will bring if he says no more: time to prepare it. */
        default void pausing(short[] pcm) {}
        /** he goes on: that was not the end */
        default void goesOn() {}
    }
    /** How hard it is to interrupt: nobody talks · the answer plays in a headset · on the loudspeaker · not at all */
    static final int FREE = 0, HEADSET = 1, SPEAKER = 2, CLOSED = 3;

    static final int MS = 32;
    private static final float VOICE = 0.5f, SILENCE = 0.35f;
    private static final int BEFORE = 14;                       // 450 ms from before it was clear that he speaks
    // Silence that ends a sentence: 480 ms, 640 ms in a long one (0.7.1; was 770 and 1000). When he only took a breath and goes
    // on, nothing is lost: the agent gets both parts, and doesn't speak while he does.
    private static final int PAUSE = 15, PAUSE_LONG = 20;
    private static final int LONG = 8000 / MS, MAX = 90_000 / MS;
    private static final int MIN_VOICE = 6;                     // under 190 ms of voice it was nothing
    private static final int TAIL = 8;                          // silence kept at the end
    /** While the loudspeaker plays, a voice must be about as loud as he usually is: what echo removal leaves of the agent is quieter. */
    private static final float QUIETER = 14;                    // dB
    /** People around him: much quieter than he is. They neither start a sentence nor keep his open (0.7.1). Compared is the
     *  loudest moment of the last quarter second, because every voice goes up and down by 20 dB within a word. */
    private static final float FAR = 13;                        // dB
    private final float[] lately = new float[8];
    private int at;
    private float strong, near;                                 // how loud those moments are: sum in this sentence, his average

    private final Out out;
    private final short[][] ring = new short[BEFORE][];
    private final float[] sure = new float[BEFORE];
    private int seen;                                           // frames in the ring so far
    private boolean open;
    private short[] pcm = new short[SpeechDetector.RATE * 8];
    private int frames, voiced, quiet;
    private float sum, loud;
    private float usual = -30;                                  // how loud he speaks into this microphone (dB, 0 = the maximum)
    private boolean known;                                      // ... measured, not assumed
    private boolean told;                                       // pausing() was called

    SpeechGate(Out out) { this.out = out; }

    /** Another microphone, or the phone moved from the ear to the table: how loud he is has to be learned again. */
    void otherMicrophone() { known = false; usual = -30; }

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
            float l = loudness(f);
            boolean far = known && top(l) < near - FAR;
            if (far && p > VOICE) near -= 0.01f;                // 1 dB in 3 seconds: he may have put the phone down and be the quiet one now
            sure[seen % BEFORE] = far || (guard == SPEAKER && l < usual - QUIETER) ? 0 : p;
            seen++;
            if (!begins(guard)) return;
            open = true; told = false; frames = 0; voiced = 0; quiet = 0; sum = 0; loud = 0; strong = 0;
            for (int i = Math.max(0, seen - BEFORE); i < seen; i++) add(ring[i % BEFORE], sure[i % BEFORE]);
            quiet = 0;
            out.started();
            return;
        }
        add(f, p);
        if (told && quiet == 0) { told = false; out.goesOn(); }
        if (!told && quiet == TAIL && voiced >= MIN_VOICE) { told = true; out.pausing(Arrays.copyOf(pcm, frames * SpeechDetector.FRAME)); }
        if (quiet < (frames > LONG ? PAUSE_LONG : PAUSE) && frames < MAX) return;
        open = false; seen = 0; Arrays.fill(sure, 0);
        if (voiced < MIN_VOICE) { out.dropped(); return; }
        float now = Math.max(-50, loud / voiced);
        usual = known ? usual + (now > usual ? 0.5f : 0.2f) * (now - usual) : now;
        float top = strong / voiced;
        near = known ? near + (top > near ? 0.5f : 0.2f) * (top - near) : top;
        known = true;
        int keep = frames - Math.max(0, quiet - TAIL);
        out.ended(Arrays.copyOf(pcm, keep * SpeechDetector.FRAME), voiced * MS, Math.round(100 * sum / voiced));
    }

    private float top(float now) {
        lately[at++ % lately.length] = now;
        float m = -90;
        for (float x : lately) m = Math.max(m, x);
        return m;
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
        float l = loudness(f), top = top(l);
        // somebody else, further away? Compared with this sentence, or with his earlier ones while it is still short
        boolean far = voiced >= 20 ? top < strong / voiced - FAR : known && top < near - FAR;
        if (p > VOICE && !far) { voiced++; sum += p; loud += l; strong += top; quiet = 0; }
        else if (far || p < SILENCE || quiet > 0) quiet++;
    }

    /** in dB: 0 = as loud as it gets, -90 = silence */
    static float loudness(short[] f) {
        double s = 0;
        for (short v : f) s += (double) v * v;
        return (float) (10 * Math.log10(s / f.length / (32768.0 * 32768.0) + 1e-9));
    }
}
