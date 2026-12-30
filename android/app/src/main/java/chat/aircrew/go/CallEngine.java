package chat.aircrew.go;

import android.os.Handler;
import android.os.SystemClock;
import java.io.File;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A phone call with an agent (0.7.0): he talks, the agent answers out loud, he may interrupt. Telegram bots can't take
 * calls, so every sentence travels as a voice message to the agent's bot and the answer comes back as short voice
 * messages. The format is written down in Pantheon's calls.py (top of the file); change both together.
 *
 * This class is only the conversation: who talks now, what is played next, what to do when nothing comes. Telegram is
 * CallLine, microphone and loudspeaker are CallAudio, staying alive with the screen off is CallService.
 * Everything here runs on one thread (the handler's).
 */
final class CallEngine implements SpeechGate.Out {
    interface Line {
        void text(String text);
        /** sentence n; pcm is turned into a voice message on the way */
        void voice(int n, short[] pcm, String caption);
        /** this will probably be sent in a moment: make the file and start the upload (null = no, he goes on talking) */
        default void prepare(short[] pcm) {}
        void fetch(int fileId);
        /** take back what this phone wrote (nobody picked up) */
        void takeBack();
    }
    enum Tone { RING, WAIT, ERROR, END }
    interface Audio {
        void open(CallEngine call);
        void close();
        void play(File f, Runnable done);
        void pause();
        void resume();
        void stop();
        void tone(Tone t);
        /** true = he wears it or it is the car: hardly any echo */
        boolean headset();
        /** Bluetooth: every voice sounds different through it */
        default boolean bluetooth() { return false; }
    }
    interface Watcher {
        void changed(JSONObject state);
        void over();
    }

    private static final long PICK_UP_MS = 40_000, LOST_MS = 60_000, SILENT_MS = 5 * 60_000, WAIT_MS = 6000, WAIT_EVERY_MS = 5000, RING_EVERY_MS = 3000, BREATH_MS = 1200;

    private static final class Part { int fileId; File file; String words; boolean sound; }
    private static final class Answer {
        final TreeMap<Integer, Part> parts = new TreeMap<>();
        int next = 1;                       // the part to play now
        boolean complete, bye, skipped;
        boolean over() { return skipped || (complete && (parts.isEmpty() || next > parts.lastKey())); }
    }

    final String id;
    final long chat;
    final String name;
    private final Line line;
    private final Audio audio;
    private final Watcher watcher;
    private final Handler h;

    private final Map<Integer, Answer> answers = new HashMap<>();
    private final Set<Integer> nothing = new HashSet<>();        // sentences that were a noise
    private final Set<Integer> cuts = new HashSet<>();           // sentences that interrupted the agent
    private final Map<Integer, Long> sentAt = new HashMap<>();
    private int sent;                       // number of his last sentence
    private int playing = -1;               // the answer whose part is in the player (also while paused)
    private boolean hearing, muted, hold, ended;
    private int echoes;
    private long startedAt, pickedUp, pickedUpWall, news, lastTone;
    private long partEnd;
    private String heard = "", saying = "", note = "", shown = "";
    private volatile int guard = SpeechGate.CLOSED;              // read by the microphone's thread

    CallEngine(String id, long chat, String name, Handler h, Line line, Audio audio, Watcher watcher) {
        this.id = id; this.chat = chat; this.name = name; this.h = h; this.line = line; this.audio = audio; this.watcher = watcher;
    }

    int guard() { return guard; }
    void post(Runnable r) { h.post(r); }

    void start() {
        post(() -> {
            startedAt = news = now();
            answers.put(0, new Answer());
            line.text("/call start " + id);
            audio.open(this);
            publish();
            h.postDelayed(this::tick, 300);
        });
    }

    // ---- his buttons ------------------------------------------------------------------------------------------------
    void hangUp() { post(() -> end("")); }
    void mute(boolean on) { post(() -> { muted = on; if (on) hearing = false; next(); }); }
    boolean muted() { return muted; }
    /** Tap: stop talking, I want to say something. */
    void interrupt() {
        post(() -> {
            Answer a = answers.get(turn());
            if (ended || a == null || a.over() || pickedUp == 0) return;
            a.skipped = true;
            audio.stop(); playing = -1; saying = "";
            news = now();
            next();
        });
    }
    /** A real phone call came in (true), or it is over (false). */
    void hold(boolean on) { post(() -> { if (ended || hold == on) return; hold = on; hearing = false; news = now(); next(); }); }
    void refresh() { post(this::publish); }
    void fail(String why) { post(() -> end(why)); }

    // ---- the microphone (called on its own thread) --------------------------------------------------------------------
    @Override public void started() { post(() -> { if (ended || muted || hold) return; hearing = true; note = ""; next(); }); }
    @Override public void pausing(short[] pcm) { post(() -> { if (!ended && !muted && !hold && hearing) line.prepare(pcm); }); }
    @Override public void goesOn() { post(() -> line.prepare(null)); }
    @Override public void dropped() { post(() -> { hearing = false; next(); }); }
    @Override public void ended(short[] pcm, int ms, int sure) {
        post(() -> {
            if (ended || muted || hold || !hearing) return;
            hearing = false;
            int t = turn();
            Answer a = answers.get(t);
            // what he interrupted, so that the agent knows what he heard, and can tell an echo of its own voice
            int part = a == null ? 0 : playing == t || (a.skipped && !a.parts.isEmpty()) ? a.next : a.over() ? 0 : a.next - 1;
            // he went on before the answer to his last words was heard: "cut=t.0"
            boolean unheard = t > 0 && part == 0 && (a == null || (!a.over() && a.next == 1));
            int n = ++sent;
            if (playing == t) cuts.add(n);
            sentAt.put(n, now());
            news = now();
            heard = saying = "";
            // no sound here: he found the beep annoying (0.7.1). The screen says "Thinking…"
            line.voice(n, pcm, "📞 " + id + " " + n + " ms=" + ms + " p=" + sure + (audio.bluetooth() ? " mic=bt" : "")
                + (part > 0 || unheard ? " cut=" + t + "." + part : ""));
            next();
        });
    }

    // ---- what comes from the agent (CallLine) ---------------------------------------------------------------------------
    void part(int n, int p, int fileId, String understood, String words) {
        post(() -> {
            if (ended) return;
            news = now();
            if (pickedUp == 0) { pickedUp = now(); pickedUpWall = System.currentTimeMillis(); TdCore.log("call: picked up after " + secs(startedAt)); }
            Answer a = answers.get(n);
            if (a == null) {
                answers.put(n, a = new Answer());
                Long t = sentAt.get(n);
                if (t != null) TdCore.log("call: answer " + n + " after " + secs(t));
            }
            if (a.parts.containsKey(p)) return;                        // sent twice
            Part x = new Part(); x.fileId = fileId; x.words = words; x.sound = fileId != 0;
            a.parts.put(p, x);
            if (!understood.isEmpty()) heard = understood;
            if (x.sound) line.fetch(fileId);
            next();
        });
    }
    void word(int n, String word) {
        post(() -> {
            if (ended) return;
            news = now();
            if (word.equals("gone")) { end("The call was cut off."); return; }
            if (word.equals("nothing")) {
                nothing.add(n);
                if (cuts.contains(n) && !audio.headset()) echoes++;
            } else if (word.startsWith("done")) {
                Answer a = answers.get(n);
                if (a == null) answers.put(n, a = new Answer());
                a.complete = true;
                a.bye = word.contains("bye");
            }
            next();
        });
    }
    void file(int fileId, File f) {
        post(() -> {
            for (Answer a : answers.values()) for (Part p : a.parts.values()) if (p.sound && p.fileId == fileId) p.file = f;
            next();
        });
    }
    void lost(int n) {
        post(() -> {
            if (ended) return;
            if (n == 0) { end("Telegram didn't take the call."); return; }
            nothing.add(n);
            note = "That didn't get through. Say it again, please.";
            audio.tone(Tone.ERROR);
            next();
        });
    }

    // ---- the conversation -------------------------------------------------------------------------------------------------
    /** The sentence whose answer counts: the last one that was not a noise (0 = the greeting). */
    private int turn() { int n = sent; while (n > 0 && nothing.contains(n)) n--; return n; }

    /** Look at everything and do what fits now. Called after every change. */
    private void next() {
        if (ended) return;
        int t = turn();
        Answer a = answers.get(t);
        if (hold || hearing) audio.pause();
        else if (a != null && !a.over()) {
            if (playing >= 0 && playing != t) { audio.stop(); playing = -1; }
            if (playing == t) { saying = a.parts.get(a.next).words; audio.resume(); }
            else play(t, a);
        }
        if (a != null && a.over() && playing < 0 && !hearing) {
            saying = "";
            if (a.bye && !a.skipped) { end(""); return; }
        }
        publish();
    }
    private void play(int t, Answer a) {
        Part p = a.parts.get(a.next);
        while (p != null && !p.sound) { saying = p.words; a.next++; p = a.parts.get(a.next); }     // no voice for it: show the words
        if (p == null || p.file == null) return;
        saying = p.words;
        playing = t;
        Long at = sentAt.get(t);
        if (a.next == 1 && at != null) TdCore.log("call: first words " + secs(at) + " after sentence " + t);
        audio.play(p.file, () -> {
            if (playing != t) return;
            playing = -1; a.next++; news = partEnd = now();
            next();
        });
    }

    private String state() {
        if (ended) return "ended";
        if (pickedUp == 0) return "ringing";
        if (hold) return "hold";
        if (hearing) return "hearing";
        if (speaking()) return "speaking";
        Answer a = answers.get(turn());
        if (a != null && a.over()) return "listening";
        return a != null && a.next > 1 && now() - partEnd < BREATH_MS ? "speaking" : "thinking";      // between two parts
    }

    /** Is an answer being played? Not when the player only holds an older answer, in case his last sentence turns out to be a noise */
    private boolean speaking() { return playing >= 0 && playing == turn(); }

    private void tick() {
        if (ended) return;
        long t = now(), quiet = t - news;
        switch (state()) {
            case "ringing":
                if (t - startedAt > PICK_UP_MS) { line.takeBack(); end("No answer."); return; }
                if (t - lastTone >= RING_EVERY_MS) { lastTone = t; audio.tone(Tone.RING); }
                break;
            case "thinking":
                if (quiet > LOST_MS) {
                    int n = turn();
                    Answer a = answers.get(n);
                    if (a == null) answers.put(n, a = new Answer());
                    a.skipped = true;
                    news = t;
                    note = "No answer to that. Say it again, please.";
                    TdCore.log("call: no answer to " + n);
                    audio.tone(Tone.ERROR);
                    next();
                } else if (quiet > WAIT_MS && t - lastTone > WAIT_EVERY_MS) { lastTone = t; audio.tone(Tone.WAIT); }
                break;
            case "listening":
                if (quiet > SILENT_MS) { end("Nobody spoke for five minutes."); return; }
                break;
            default: if (!hold) news = t;
        }
        if (!state().equals(shown)) publish();
        h.postDelayed(this::tick, 500);
    }

    private void end(String why) {
        if (ended) return;
        int secs = pickedUp == 0 ? 0 : (int) ((now() - pickedUp) / 1000);
        ended = true; hearing = false; note = why; saying = "";
        guard = SpeechGate.CLOSED;
        audio.stop();
        audio.tone(Tone.END);
        line.text("/call end " + id + " " + secs);
        TdCore.log("call: over after " + secs + " s, " + sent + " sentences, " + echoes + " echoes" + (why.isEmpty() ? "" : " (" + why + ")"));
        publish();
        h.postDelayed(() -> { audio.close(); watcher.over(); }, 700);
    }

    private void publish() {
        String st = shown = state();
        guard = ended || pickedUp == 0 || hold || muted ? SpeechGate.CLOSED
            : !speaking() || hearing ? SpeechGate.FREE
            : audio.headset() ? SpeechGate.HEADSET
            : echoes < 3 ? SpeechGate.SPEAKER : SpeechGate.CLOSED;          // it keeps hearing itself: a tap still interrupts
        watcher.changed(snapshot(st));
    }
    /** what the call screen shows */
    JSONObject snapshot(String st) {
        try {
            return new JSONObject().put("id", id).put("chatId", chat).put("name", name).put("state", st).put("since", pickedUpWall)
                .put("heard", heard).put("saying", saying).put("note", note).put("muted", muted).put("tapOnly", echoes >= 3 && !audio.headset());
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    private static long now() { return SystemClock.elapsedRealtime(); }
    private static String secs(long since) { return Math.round((now() - since) / 100f) / 10f + " s"; }
}
