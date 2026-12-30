package chat.aircrew.go;

import android.content.Context;
import android.os.SystemClock;
import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** A call's way through Telegram (0.7.0): his sentences out, the agent's answers in. Format: Pantheon's calls.py. */
final class CallLine implements CallEngine.Line {
    /** first line of every message that belongs to a call: 📞 <call> <sentence>[.<part>] [word] */
    private static final Pattern HEAD = Pattern.compile("^📞 ([0-9a-f]{6}) (\\d{1,4})(?:\\.(\\d{1,4}))?(?: ([a-z ]+))?$");
    static final Pattern TRAFFIC = Pattern.compile("^(📞 [0-9a-f]{6} \\d|/call (start|end) [0-9a-f]{6})");
    private static final String MINE = "native:call:";
    private static volatile CallLine live;

    private final Context c;
    private final long chat;
    private final String id;
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private CallEngine call;
    private final Map<Long, Integer> underway = new HashMap<>();     // message on its way -> sentence (0 = start, -1 = end)
    private final Set<Long> mine = new HashSet<>();
    private volatile long said, asked;                               // when the last sentence ended, when the last part was asked for
    private final Set<Integer> wanted = new HashSet<>(), fetched = new HashSet<>();

    CallLine(Context c, long chat, String id) { this.c = c; this.chat = chat; this.id = id; }

    void connect(CallEngine e) { call = e; live = this; }
    synchronized void close() {
        if (live == this) live = null;
        work.shutdown();
        for (int f : fetched) ask(() -> new JSONObject().put("@type", "deleteFile").put("file_id", f).put("@extra", MINE + "clean"));   // spoken once, not kept
    }

    // ---- out --------------------------------------------------------------------------------------------------------------
    @Override public void text(String text) {
        send(text.startsWith("/call start") ? 0 : -1, () -> new JSONObject().put("@type", "inputMessageText").put("text", formatted(text)));
    }
    /** The sentence that is ready before we know that it is one (only the worker thread looks at these). */
    private short[] readyPcm; private File ready;

    /** He paused: write the file and let Telegram have it already. If he said no more, only the message itself is missing (0.7.1). */
    @Override public void prepare(short[] pcm) {
        work.execute(() -> {
            ready = null; readyPcm = null;                           // what was already on its way is a few KB: leave it
            if (pcm == null) return;
            try { File f = file(pcm); ready = f; readyPcm = pcm; }
            catch (IOException e) { TdCore.log("call: " + e.getMessage()); return; }        // voice() tries again
            String path = ready.getAbsolutePath();
            ask(() -> new JSONObject().put("@type", "preliminaryUploadFile").put("file", new JSONObject().put("@type", "inputFileLocal").put("path", path))
                .put("file_type", new JSONObject().put("@type", "fileTypeVoiceNote")).put("priority", 32).put("@extra", MINE + "early"));
        });
    }
    private File file(short[] pcm) throws IOException {
        File d = new File(c.getCacheDir(), "outgoing"); d.mkdirs();         // tidied up after three days, like all that is sent
        File f = new File(d, System.currentTimeMillis() + "_call.ogg");
        OpusFile.write(f, pcm, SpeechDetector.RATE);
        return f;
    }
    @Override public void voice(int n, short[] pcm, String caption) {
        said = SystemClock.elapsedRealtime();
        work.execute(() -> {
            File f;
            if (ready != null && java.util.Arrays.equals(readyPcm, pcm)) f = ready;
            else try { f = file(pcm); } catch (IOException e) { TdCore.log("call: " + e.getMessage()); call.lost(n); return; }
            ready = null; readyPcm = null;
            int secs = Math.max(1, Math.round(pcm.length / (float) SpeechDetector.RATE));
            send(n, () -> new JSONObject().put("@type", "inputMessageVoiceNote").put("caption", formatted(caption))
                .put("voice_note", new JSONObject().put("@type", "inputVoiceNote").put("duration", secs).put("waveform", "")
                    .put("voice_note", new JSONObject().put("@type", "inputFileLocal").put("path", f.getAbsolutePath()))));
        });
    }
    @Override public void fetch(int fileId) {
        synchronized (this) { wanted.add(fileId); fetched.add(fileId); }
        asked = SystemClock.elapsedRealtime();
        ask(() -> new JSONObject().put("@type", "downloadFile").put("file_id", fileId).put("priority", 32).put("offset", 0).put("limit", 0)
            .put("synchronous", false).put("@extra", MINE + "file"));
    }
    @Override public synchronized void takeBack() {
        JSONArray ids = new JSONArray(mine);
        for (Long m : underway.keySet()) ids.put(m);
        if (ids.length() == 0) return;
        ask(() -> new JSONObject().put("@type", "deleteMessages").put("chat_id", chat).put("message_ids", ids).put("revoke", true).put("@extra", MINE + "back"));
    }

    private interface Make { JSONObject json() throws JSONException; }
    private static JSONObject formatted(String t) throws JSONException { return new JSONObject().put("@type", "formattedText").put("text", t); }
    private static void ask(Make m) {
        try { TdCore.sendWhenReady(m.json().toString()); } catch (JSONException e) { TdCore.log("call: " + e.getMessage()); }
    }
    private void send(int n, Make content) {
        ask(() -> new JSONObject().put("@type", "sendMessage").put("chat_id", chat).put("input_message_content", content.json())
            .put("options", new JSONObject().put("@type", "messageSendOptions").put("disable_notification", true))
            .put("@extra", MINE + "sent:" + n));
    }

    // ---- in: from TdCore, on TDLib's thread -----------------------------------------------------------------------------------
    static boolean active() { return live != null; }
    static void update(JSONObject u) throws JSONException { CallLine l = live; if (l != null) l.look(u); }

    private synchronized void look(JSONObject u) throws JSONException {
        switch (u.getString("@type")) {
            case "updateNewMessage": message(u.getJSONObject("message")); break;
            case "updateFile": file(u.getJSONObject("file")); break;
            case "updateMessageSendSucceeded":
                Integer sent = underway.remove(u.getLong("old_message_id"));
                if (sent == null) break;
                mine.add(u.getJSONObject("message").getLong("id"));
                if (sent > 0) TdCore.log("call: sentence " + sent + " at Telegram after " + (SystemClock.elapsedRealtime() - said) + " ms");
                break;
            case "updateMessageSendFailed": {
                Integer n = underway.remove(u.getLong("old_message_id"));
                if (n != null) failed(n, u.optJSONObject("error"));
                break;
            }
            default:
        }
    }
    private void failed(int n, JSONObject error) {
        TdCore.log("call: message " + n + " not sent: " + (error == null ? "?" : error.optString("message")));
        if (n >= 0) call.lost(n);
    }
    /** Telegram's answer to one of the requests above */
    static void answer(JSONObject r) throws JSONException {
        CallLine l = live; if (l == null) return;
        String what = r.getString("@extra").substring(MINE.length());
        boolean error = "error".equals(r.optString("@type"));
        synchronized (l) {
            if (what.startsWith("sent:")) {
                int n = Integer.parseInt(what.substring(5));
                if (error) l.failed(n, r); else l.underway.put(r.getLong("id"), n);
            } else if (what.equals("early")) {
                if (error) TdCore.log("call: early upload: " + r.optString("message"));      // it goes with the message then
            } else if (what.equals("file")) { if (error) TdCore.log("call: download: " + r.optString("message")); else l.file(r); }
        }
    }

    private void message(JSONObject m) throws JSONException {
        if (m.getLong("chat_id") != chat || m.optBoolean("is_outgoing")) return;
        JSONObject content = m.getJSONObject("content");
        JSONObject t = content.optJSONObject("text"); if (t == null) t = content.optJSONObject("caption");
        String[] ls = (t == null ? "" : t.optString("text")).split("\n", 2);
        Matcher h = HEAD.matcher(ls[0].trim());
        if (!h.matches() || !h.group(1).equals(id)) return;
        long mid = m.getLong("id");
        ask(() -> new JSONObject().put("@type", "viewMessages").put("chat_id", chat).put("message_ids", new JSONArray().put(mid)).put("force_read", true)
            .put("@extra", MINE + "read"));
        int n = Integer.parseInt(h.group(2));
        if (h.group(3) == null) { call.word(n, h.group(4) == null ? "" : h.group(4)); return; }
        String words = ls.length > 1 ? ls[1] : "", understood = "";
        if (words.startsWith("🗣 ")) {
            int end = words.indexOf('\n');
            understood = words.substring(3, end < 0 ? words.length() : end);
            words = end < 0 ? "" : words.substring(end + 1);
        }
        JSONObject v = content.optJSONObject("voice_note"), f = v == null ? null : v.optJSONObject("voice");
        call.part(n, Integer.parseInt(h.group(3)), f == null ? 0 : f.getInt("id"), understood, words.trim());
    }
    private void file(JSONObject f) {
        JSONObject l = f.optJSONObject("local");
        if (l == null || !l.optBoolean("is_downloading_completed") || !wanted.remove(f.optInt("id"))) return;
        TdCore.log("call: voice fetched in " + (SystemClock.elapsedRealtime() - asked) + " ms");
        call.file(f.optInt("id"), new File(l.optString("path")));
    }
}
