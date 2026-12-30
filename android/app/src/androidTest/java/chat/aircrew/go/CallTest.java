package chat.aircrew.go;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** A call without Telegram, microphone and loudspeaker: cutting sentences, the voice file, and who talks when. */
@RunWith(AndroidJUnit4.class)
public class CallTest {
    // ---- hearing ---------------------------------------------------------------------------------------------------------
    private static short[] wav(String name) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (InputStream i = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("call/" + name)) {
            byte[] buf = new byte[1 << 16]; for (int n; (n = i.read(buf)) > 0; ) b.write(buf, 0, n);
        }
        ByteBuffer d = ByteBuffer.wrap(b.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
        int at = 12;                                                    // find the "data" chunk
        while (d.getInt(at) != 0x61746164) at += 8 + d.getInt(at + 4);
        short[] s = new short[d.getInt(at + 4) / 2];
        d.position(at + 8); d.asShortBuffer().get(s);
        return s;
    }
    private static short[] early;
    private static List<String> cut(short[] s, int guard, List<short[]> keep) throws Exception {
        List<String> out = new ArrayList<>();
        SpeechGate g = new SpeechGate(new SpeechGate.Out() {
            @Override public void started() { out.add("start"); }
            @Override public void ended(short[] pcm, int ms, int sure) { assertTrue("made ready in time", java.util.Arrays.equals(early, pcm)); out.add("end " + pcm.length / 16 + " ms, voice " + ms + ", sure " + sure); if (keep != null) keep.add(pcm); }
            @Override public void dropped() { out.add("dropped"); }
            @Override public void pausing(short[] pcm) { early = pcm; }
            @Override public void goesOn() { early = null; }
        });
        Context c = InstrumentationRegistry.getInstrumentation().getTargetContext();
        long t = System.nanoTime(); int n = 0;
        try (SpeechDetector v = new SpeechDetector(c)) {
            short[] f = new short[SpeechDetector.FRAME];
            for (int i = 0; i + f.length <= s.length; i += f.length, n++) { System.arraycopy(s, i, f, 0, f.length); g.frame(f, v.voice(f), guard); }
        }
        android.util.Log.i("CallTest", out + " · " + (System.nanoTime() - t) / 1000 / Math.max(1, n) + " µs per 32 ms");
        return out;
    }

    @Test public void cutsSentences() throws Exception {
        List<short[]> said = new ArrayList<>();
        List<String> r = cut(wav("talk.wav"), SpeechGate.FREE, said);
        r.removeIf(x -> x.equals("start") || x.equals("dropped"));
        assertEquals("three sentences, the noise is none: " + r, 3, said.size());
        assertTrue("short one, 0.4 s of voice: " + r, said.get(0).length / 16 > 700 && said.get(0).length / 16 < 2400);
        assertTrue("long one in one piece ~7 s: " + r, said.get(1).length / 16 > 6000 && said.get(1).length / 16 < 8200);
    }
    /** Others talk around him, further away: his sentence ends when he stops, and theirs are not sent. */
    @Test public void peopleAroundHim() throws Exception {
        short[] w = wav("talk.wav");
        List<short[]> alone = new ArrayList<>(), crowd = new ArrayList<>(), later = new ArrayList<>();
        cut(w, SpeechGate.FREE, alone);
        short[] own = alone.get(1);                                      // ~7 s, spoken near the phone
        short[] mix = new short[own.length * 3];
        System.arraycopy(own, 0, mix, 0, own.length);                    // he speaks, then the others go on
        for (int i = 0; i < mix.length; i++) mix[i] = (short) Math.max(-32768, Math.min(32767, mix[i] + own[(i + 30000) % own.length] / 10));
        List<String> r = cut(mix, SpeechGate.FREE, crowd);
        assertEquals("one sentence, his: " + r, 1, crowd.size());
        assertTrue("and it ended when he stopped: " + r, crowd.get(0).length < own.length + 16000);
        // ten times quieter from the start = he speaks softly, nobody else was heard before: that is him
        for (int i = 0; i < w.length; i++) w[i] /= 10;
        cut(w, SpeechGate.FREE, later);
        assertEquals(3, later.size());
    }
    @Test public void whileTheAgentSpeaksItTakesMore() throws Exception {
        assertTrue(cut(wav("talk.wav"), SpeechGate.SPEAKER, null).contains("start"));
        assertFalse(cut(wav("talk.wav"), SpeechGate.CLOSED, null).contains("start"));
        short[] quiet = wav("talk.wav");
        for (int i = 0; i < quiet.length; i++) quiet[i] /= 60;          // what echo removal leaves of a loud voice
        assertFalse(cut(quiet, SpeechGate.SPEAKER, null).contains("start"));
    }
    @Test public void writesVoiceFile() throws Exception {
        Context c = InstrumentationRegistry.getInstrumentation().getTargetContext();
        List<short[]> said = new ArrayList<>();
        cut(wav("talk.wav"), SpeechGate.FREE, said);
        for (int i = 0; i < said.size(); i++) {
            File f = new File(c.getExternalFilesDir(null), "said" + i + ".ogg");
            long t = System.nanoTime();
            OpusFile.write(f, said.get(i), SpeechDetector.RATE);
            android.util.Log.i("CallTest", f.getName() + " " + f.length() + " bytes in " + (System.nanoTime() - t) / 1000000 + " ms");
            assertTrue(f.length() > 2000);
        }
    }

    // ---- talking ------------------------------------------------------------------------------------------------------------
    private HandlerThread thread;
    private Handler h;
    private final List<String> did = Collections.synchronizedList(new ArrayList<>());
    private volatile Runnable playing;
    private volatile JSONObject state;
    private volatile boolean over, headset;
    private CallEngine call;

    private void start() {
        call = new CallEngine("abc123", 700, "Ada", h, new CallEngine.Line() {
            @Override public void text(String t) { did.add(t); }
            @Override public void voice(int n, short[] pcm, String caption) { did.add("say " + caption); }
            @Override public void fetch(int f) { }
            @Override public void takeBack() { did.add("take back"); }
        }, new CallEngine.Audio() {
            @Override public void open(CallEngine c) { did.add("open"); }
            @Override public void close() { did.add("close"); }
            @Override public void play(File f, Runnable done) { did.add("play " + f.getName()); playing = done; }
            @Override public void pause() { if (playing != null) did.add("pause"); }
            @Override public void resume() { }
            @Override public void stop() { if (playing != null) did.add("stop"); playing = null; }
            @Override public void tone(CallEngine.Tone t) { }
            @Override public boolean headset() { return headset; }
        }, new CallEngine.Watcher() {
            @Override public void changed(JSONObject s) { state = s; }
            @Override public void over() { over = true; }
        });
        call.start(); idle();
    }
    private void idle() {                                               // until the call's thread has done all that was posted
        java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
        h.post(() -> h.post(l::countDown));
        try { assertTrue(l.await(5, java.util.concurrent.TimeUnit.SECONDS)); } catch (InterruptedException e) { throw new AssertionError(e); }
    }
    private String now() { idle(); return state.optString("state"); }
    private void agent(int n, int p, String words) { call.part(n, p, n * 100 + p, p == 1 && n > 0 ? "understood " + n : "", words); call.file(n * 100 + p, new File("/x/" + n + "." + p)); idle(); }
    private void played() { Runnable r = playing; playing = null; h.post(r); idle(); }
    private void say() { call.started(); call.ended(new short[16000], 900, 95); idle(); }
    private String last() { idle(); return did.get(did.size() - 1); }
    private void pickUp() { start(); agent(0, 1, "Hi Chris."); call.word(0, "done"); played(); assertEquals("listening", now()); did.clear(); }

    @Before public void up() { thread = new HandlerThread("t"); thread.start(); h = new Handler(thread.getLooper()); }
    @After public void down() { thread.quitSafely(); }

    @Test public void aNormalCall() {
        start();
        assertEquals("ringing", now()); assertEquals(SpeechGate.CLOSED, call.guard());
        assertTrue(did.contains("/call start abc123"));
        agent(0, 1, "Hi Chris."); assertEquals("speaking", now()); assertEquals("Hi Chris.", state.optString("saying"));
        call.word(0, "done"); assertEquals("speaking", now());
        played(); assertEquals("listening", now()); assertEquals(SpeechGate.FREE, call.guard());
        call.started(); assertEquals("hearing", now());
        call.ended(new short[16000], 900, 95); assertEquals("thinking", now());
        assertEquals("say 📞 abc123 1 ms=900 p=95", last());
        agent(1, 1, "First."); assertEquals("speaking", now()); assertEquals("understood 1", state.optString("heard"));
        played(); assertEquals("a breath between two parts", "speaking", now());
        assertEquals("but he can talk now", SpeechGate.FREE, call.guard());
        try { Thread.sleep(1900); } catch (InterruptedException e) { throw new AssertionError(e); }
        assertEquals("it takes longer", "thinking", now());
        agent(1, 2, "Second."); assertEquals("play 1.2", last());
        call.word(1, "done"); played(); assertEquals("listening", now());
        say(); agent(2, 1, "Bye."); call.word(2, "done bye"); played();
        assertEquals("ended", now()); assertTrue(did.contains("/call end abc123 0") || did.stream().anyMatch(x -> x.startsWith("/call end abc123 ")));
    }
    @Test public void heInterrupts() {
        pickUp(); say(); agent(1, 1, "One."); played(); agent(1, 2, "Two."); did.clear();
        assertEquals(SpeechGate.SPEAKER, call.guard());
        call.started(); idle(); assertTrue("falls silent at once", did.contains("pause"));
        call.ended(new short[16000], 900, 95);
        assertEquals("say 📞 abc123 2 ms=900 p=95 cut=1.2", last()); assertEquals("thinking", now());
        agent(1, 3, "Three."); assertFalse("the rest of the old answer is not played", did.contains("play 1.3")); assertEquals("thinking", now());
        agent(2, 1, "New."); assertEquals("play 2.1", last()); assertTrue(did.contains("stop"));
    }
    @Test public void aNoiseChangesNothing() {
        pickUp(); say(); agent(1, 1, "One."); call.word(1, "done"); did.clear();
        say(); assertEquals("thinking", now());
        assertEquals("", state.optString("saying"));
        call.word(2, "nothing"); assertEquals("goes on with the same part", "speaking", now()); assertEquals("One.", state.optString("saying")); assertFalse(did.contains("stop")); assertFalse(did.contains("play 1.1"));
        call.started(); call.dropped(); assertEquals("speaking", now());
        played(); assertEquals("listening", now());
    }
    @Test public void heGoesOnBeforeTheAnswer() {
        pickUp(); say(); say(); assertEquals("say 📞 abc123 2 ms=900 p=95 cut=1.0", last());
        agent(1, 1, "Late."); assertEquals("thinking", now());
        agent(2, 1, "Both."); assertEquals("play 2.1", last());
    }
    @Test public void tapInterrupts() {
        pickUp(); say(); agent(1, 1, "One."); agent(1, 2, "Two."); call.interrupt(); assertEquals("listening", now());
        agent(1, 3, "Three."); assertEquals("listening", now()); assertFalse(did.contains("play 1.3"));
        say(); assertEquals("say 📞 abc123 2 ms=900 p=95 cut=1.1", last());
        agent(2, 1, "Yes?"); assertEquals("speaking", now());
    }
    @Test public void hearsItselfTooOften() {
        pickUp(); say(); agent(1, 1, "One.");
        for (int n = 2; n < 5; n++) { say(); call.word(n, "nothing"); assertEquals("speaking", now()); }
        assertEquals("only a tap interrupts now", SpeechGate.CLOSED, call.guard()); assertTrue(state.optBoolean("tapOnly"));
        call.word(1, "done"); played(); assertEquals("listening", now()); assertEquals("he is heard again", SpeechGate.FREE, call.guard());
    }
    @Test public void muteAndPhoneCall() {
        pickUp(); call.started(); call.mute(true); assertEquals("listening", now()); assertEquals(SpeechGate.CLOSED, call.guard());
        call.ended(new short[16000], 900, 95); idle(); assertTrue("nothing leaves the phone while muted", did.stream().noneMatch(x -> x.startsWith("say")));
        call.mute(false); idle(); assertEquals(SpeechGate.FREE, call.guard());
        say(); agent(1, 1, "One."); call.hold(true); assertEquals("hold", now()); assertTrue(did.contains("pause")); assertEquals(SpeechGate.CLOSED, call.guard());
        call.hold(false); assertEquals("speaking", now());
    }
    @Test public void badLine() {
        pickUp(); say(); call.lost(1); assertEquals("listening", now()); assertFalse(state.optString("note").isEmpty());
        say(); call.part(2, 1, 0, "u", "Only words."); call.word(2, "done"); assertEquals("listening", now());
        call.word(0, "gone"); assertEquals("ended", now()); idle();
    }
    @Test public void hangsUpOnce() throws Exception {
        start(); call.hangUp(); call.hangUp(); assertEquals("ended", now());
        Thread.sleep(1000); assertTrue(over); assertEquals(1, did.stream().filter(x -> x.startsWith("/call end")).count()); assertEquals(1, did.stream().filter(x -> x.equals("close")).count());
    }
}
