package chat.aircrew.go;

import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Base64;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * A whole call: the real app code (service, sound, sentences, Telegram messages) talks with the real agent on the Mac.
 * Only TDLib is played by this test. Needs Pantheon's tests/calls_phone_test.py running on the Mac, and:
 *   adb shell am instrument -w -e class chat.aircrew.go.WholeCallTest -e mac 10.0.2.2:18797 …
 */
@RunWith(AndroidJUnit4.class)
public class WholeCallTest {
    private static final AtomicLong ids = new AtomicLong(5000);
    private OutputStream out;

    private static void td(JSONObject o) {
        try { Method m = TdCore.class.getDeclaredMethod("look", String.class); m.setAccessible(true); m.invoke(null, typeFirst(o)); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    /** TDLib writes "@type" first, JSONObject in any order */
    private static String typeFirst(JSONObject o) { String t = o.optString("@type"); o.remove("@type"); String s = o.toString(); return "{\"@type\":\"" + t + "\"" + (s.length() > 2 ? "," : "") + s.substring(1); }
    private synchronized void mac(JSONObject o) { try { out.write((o + "\n").getBytes(StandardCharsets.UTF_8)); out.flush(); } catch (java.io.IOException e) { throw new AssertionError(e); } }

    /** Speaks each sentence when the call is in the wanted state for a moment. */
    private static final class Script implements CallAudio.Source {
        final Deque<JSONObject> todo = new ArrayDeque<>();
        private short[] now; private int at; private long next = SystemClock.elapsedRealtime(), since; private String last = "";
        @Override public int read(short[] f) {
            next += 32; long wait = next - SystemClock.elapsedRealtime(); if (wait > 0) SystemClock.sleep(wait);
            for (int i = 0; i < f.length; i++) f[i] = (short) (Math.random() * 60 - 30);
            JSONObject s = CallService.state(); String st = s == null ? "" : s.optString("state");
            if (!st.equals(last)) { last = st; since = next; }
            JSONObject t; synchronized (todo) { t = todo.peek(); }
            if (now == null && t != null && t.optString("when").equals(st) && next - since > t.optInt("after", 1000)) {
                byte[] b = Base64.decode(t.optString("pcm"), 0); now = new short[b.length / 2]; at = 0;
                ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(now);
                synchronized (todo) { todo.poll(); }
                android.util.Log.i("AircrewGo", "TEST he says: " + t.optString("text"));
            }
            if (now != null) {
                for (int i = 0; i < f.length && at < now.length; i++) f[i] += now[at++];
                if (at >= now.length) { now = null; android.util.Log.i("AircrewGo", "TEST he has finished"); }
            }
            return f.length;
        }
        @Override public void close() {}
    }

    /** The real microphone, the service and its notification; nobody picks up. */
    @Test public void rings() throws Exception {
        Context c = InstrumentationRegistry.getInstrumentation().getTargetContext();
        java.util.List<String> sent = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        TdCore.wire = sent::add;
        try {
            c.startActivity(new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Thread.sleep(2500);
            CallService.begin(c, 700, "Ada");
            Thread.sleep(4000);
            JSONObject s = CallService.state();
            assertTrue("rings: " + s, s != null && s.optString("state").equals("ringing"));
            assertTrue("offers a loudspeaker: " + s, s.getJSONArray("routes").toString().contains("\"speaker\""));
            android.app.Notification n = null;
            for (android.service.notification.StatusBarNotification x : c.getSystemService(android.app.NotificationManager.class).getActiveNotifications()) if (x.getId() == 8) n = x.getNotification();
            assertTrue("has a call notification", n != null && String.valueOf(n.extras.getString(android.app.Notification.EXTRA_TEMPLATE)).contains("CallStyle"));
            CallService.begin(c, 701, "Leon");                          // a second call while one is on: ignored
            Thread.sleep(300);
            CallService.call().hangUp();
            Thread.sleep(1500);
            assertTrue("over", CallService.state() == null && CallService.call() == null);
            assertTrue(sent.toString(), sent.get(0).contains("/call start ") && sent.stream().filter(x -> x.contains("/call end ")).count() == 1);
            assertTrue("sound is back to normal", c.getSystemService(android.media.AudioManager.class).getMode() == android.media.AudioManager.MODE_NORMAL);
        } finally { TdCore.wire = null; }
    }

    @Test public void talks() throws Exception {
        Bundle a = InstrumentationRegistry.getArguments();
        assumeTrue("needs the Mac", a.getString("mac") != null);
        Context c = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String[] hp = a.getString("mac").split(":");
        Script mic = new Script();
        try (Socket s = new Socket(hp[0], Integer.parseInt(hp[1]))) {
            out = s.getOutputStream();
            Thread in = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))) {
                    for (String l; (l = r.readLine()) != null; ) {
                        JSONObject o = new JSONObject(l);
                        if (o.has("pcm")) { synchronized (mic.todo) { mic.todo.add(o); } continue; }
                        long id = ids.incrementAndGet();
                        JSONObject content = new JSONObject(), text = new JSONObject().put("text", o.getString("text"));
                        if (o.has("audio")) {
                            File f = new File(c.getCacheDir(), id + ".ogg");
                            try (FileOutputStream w = new FileOutputStream(f)) { w.write(Base64.decode(o.getString("audio"), 0)); }
                            content.put("@type", "messageVoiceNote").put("caption", text).put("voice_note", new JSONObject().put("voice", new JSONObject().put("id", id)));
                        } else content.put("@type", "messageText").put("text", text);
                        td(new JSONObject().put("@type", "updateNewMessage").put("message", new JSONObject().put("id", id).put("chat_id", 700).put("is_outgoing", false).put("content", content)));
                    }
                } catch (Exception ignored) { /* the socket is closed at the end */ }
            });
            in.start();
            TdCore.wire = json -> {
                try {
                    JSONObject q = new JSONObject(json);
                    String type = q.getString("@type"), extra = q.optString("@extra");
                    if (type.equals("sendMessage")) {
                        JSONObject m = q.getJSONObject("input_message_content");
                        long id = ids.incrementAndGet();
                        td(new JSONObject().put("@type", "message").put("id", id).put("@extra", extra));
                        if (m.has("text")) mac(new JSONObject().put("text", m.getJSONObject("text").getString("text")));
                        else mac(new JSONObject().put("caption", m.getJSONObject("caption").getString("text"))
                            .put("audio", Base64.encodeToString(Files.readAllBytes(new File(m.getJSONObject("voice_note").getJSONObject("voice_note").getString("path")).toPath()), Base64.NO_WRAP)));
                        td(new JSONObject().put("@type", "updateMessageSendSucceeded").put("old_message_id", id).put("message", new JSONObject().put("id", id + 100000)));
                    } else if (type.equals("downloadFile")) {
                        td(new JSONObject().put("@type", "file").put("id", q.getInt("file_id")).put("@extra", extra)
                            .put("local", new JSONObject().put("is_downloading_completed", true).put("path", new File(c.getCacheDir(), q.getInt("file_id") + ".ogg").getAbsolutePath())));
                    }
                } catch (Exception e) { throw new AssertionError(e); }
            };
            CallAudio.pretend = mic;
            c.startActivity(new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Thread.sleep(3000);
            CallService.begin(c, 700, "Ada");
            boolean dark = a.getString("dark") != null, off = false;
            long t0 = SystemClock.elapsedRealtime(), end = t0 + 170_000;
            String last = "";
            boolean seen = false;
            while (SystemClock.elapsedRealtime() < end) {
                JSONObject st = CallService.state();
                if (st != null) seen = true; else if (seen) break;
                String now = st == null ? "" : st.optString("state") + (st.optString("heard").isEmpty() ? "" : " · heard: " + st.optString("heard")) + (st.optString("saying").isEmpty() ? "" : " · says: " + st.optString("saying")) + (st.optString("note").isEmpty() ? "" : " · note: " + st.optString("note"));
                if (!now.equals(last)) android.util.Log.i("AircrewGo", "TEST " + (SystemClock.elapsedRealtime() - t0) / 100 / 10f + " s: " + now);
                last = now;
                if (dark && !off && now.startsWith("thinking")) { off = true; InstrumentationRegistry.getInstrumentation().getUiAutomation().executeShellCommand("input keyevent KEYCODE_SLEEP").close(); android.util.Log.i("AircrewGo", "TEST screen off"); }
                Thread.sleep(50);
            }
            assertTrue("the call ended", seen && CallService.state() == null);
            assertTrue("everything was said: " + mic.todo.size() + " left", mic.todo.isEmpty());
            Thread.sleep(500);
        } finally { TdCore.wire = null; CallAudio.pretend = null; }
    }
}
