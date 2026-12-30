package chat.aircrew.go;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Shader;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.app.Person;
import androidx.core.app.RemoteInput;
import androidx.core.graphics.drawable.IconCompat;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Android notifications (0.6.0), built from TDLib's own notification list (updateNotificationGroup). TDLib already
 * respects muted chats, waits 30 s while another device is in use, and takes a notification back when the message is
 * read or deleted anywhere — so reading on the Mac also clears the phone.
 *
 * On top of that, for agents: a request (🙋, see ai-gram docs/AGENT_CONVENTIONS.md) gets its own notification with
 * Yes / Reply / Not now, and progress chatter never pings. The buttons only work on an unlocked phone.
 */
final class Notifier {
    static final String CH_ASKS = "asks", CH_MESSAGES = "messages", CH_SERVICE = "service", CH_CALL = "call";
    static final String REPLY_KEY = "reply";
    private static final String ASK_MARK = "🙋 Needs your ";
    private static final String[] CHATTER = { "⏳ working…", "⚡ side", "🧠 how I got there", "💡" };
    private static final int MAX_LINES = 6;

    private static final class Line { long messageId; String text; long when; }
    private static final class Ask { long chatId; long messageId; }

    private static final Map<Long, String> titles = new HashMap<>();
    private static final Map<Long, String> photos = new HashMap<>();      // chat -> local path
    private static final Map<Integer, Long> photoFiles = new HashMap<>(); // file id -> chat, until downloaded
    private static final Set<Long> owned = new HashSet<>();               // my agents (private chat id = user id)
    private static final Map<Long, LinkedHashMap<Integer, Line>> lines = new HashMap<>();
    private static final Map<Integer, Ask> asks = new HashMap<>();        // TDLib notification id -> request
    private static long lastAlert;

    private Notifier() {}

    // ---- settings -------------------------------------------------------------------------------------------------
    static boolean enabled(Context c) { return TdCore.prefs(c).getBoolean("notify", false); }
    static String scope(Context c) { return TdCore.prefs(c).getString("scope", "crew"); }
    static void save(Context c, boolean on, String scope) {
        SharedPreferences.Editor e = TdCore.prefs(c).edit().putBoolean("notify", on);
        if (scope != null) e.putString("scope", scope);
        e.apply();
    }
    static boolean allowed(Context c) {
        if (Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false;
        return NotificationManagerCompat.from(c).areNotificationsEnabled();
    }
    /** TDLib keeps a notification list only when told how many groups to track. */
    static void applyOptions() {
        Context c = TdCore.app(); if (c == null) return;
        boolean on = enabled(c);
        option("notification_group_size_max", 10);
        option("notification_group_count_max", on ? 25 : 0);
    }
    private static void option(String name, int v) {
        TdCore.send("{\"@type\":\"setOption\",\"name\":\"" + name + "\",\"value\":{\"@type\":\"optionValueInteger\",\"value\":\"" + v + "\"}}");
    }
    static void channels(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        NotificationChannel a = new NotificationChannel(CH_ASKS, "Needs your yes or answer", NotificationManager.IMPORTANCE_HIGH);
        a.setDescription("An agent waits for you");
        NotificationChannel m = new NotificationChannel(CH_MESSAGES, "Messages", NotificationManager.IMPORTANCE_DEFAULT);
        NotificationChannel s = new NotificationChannel(CH_SERVICE, "Connection", NotificationManager.IMPORTANCE_MIN);
        s.setDescription("Keeps Aircrew Go connected while it is closed");
        s.setShowBadge(false);
        NotificationChannel k = new NotificationChannel(CH_CALL, "Calls", NotificationManager.IMPORTANCE_DEFAULT);
        k.setDescription("While you are on the phone with an agent");
        k.setSound(null, null);
        nm.createNotificationChannel(a); nm.createNotificationChannel(m); nm.createNotificationChannel(s); nm.createNotificationChannel(k);
    }

    // ---- what TDLib tells about chats -----------------------------------------------------------------------------
    static synchronized void chat(JSONObject c) {
        long id = c.optLong("id");
        titles.put(id, c.optString("title"));
        photo(id, c.optJSONObject("photo"));
    }
    static synchronized void title(long chat, String t) { titles.put(chat, t); }
    static synchronized void photo(long chat, JSONObject p) {
        JSONObject f = p == null ? null : p.optJSONObject("small");
        if (f == null) { photos.remove(chat); return; }
        photoFiles.put(f.optInt("id"), chat);
        file(f);
    }
    static synchronized void file(JSONObject f) {
        Long chat = photoFiles.get(f.optInt("id")); if (chat == null) return;
        JSONObject l = f.optJSONObject("local");
        if (l != null && l.optBoolean("is_downloading_completed")) photos.put(chat, l.optString("path"));
    }
    static synchronized void bot(JSONObject u) {
        JSONObject t = u.optJSONObject("type");
        if (t != null && t.optBoolean("can_be_edited")) owned.add(u.optLong("id")); else owned.remove(u.optLong("id"));
    }

    // ---- notifications --------------------------------------------------------------------------------------------
    static synchronized void group(JSONObject u) throws JSONException {
        Context c = TdCore.app(); if (c == null) return;
        long chat = u.getLong("chat_id");
        JSONArray gone = u.optJSONArray("removed_notification_ids");
        boolean redraw = false;
        for (int i = 0; gone != null && i < gone.length(); i++) redraw |= remove(c, chat, gone.getInt(i));
        JSONArray added = u.optJSONArray("added_notifications");
        // on screen: the chat list and "Waiting for you" already show it
        boolean show = enabled(c) && !TdCore.visible;
        boolean alert = false;
        for (int i = 0; show && added != null && i < added.length(); i++) {
            JSONObject n = added.getJSONObject(i), type = n.getJSONObject("type");
            if (!"notificationTypeNewMessage".equals(type.optString("@type"))) continue;
            JSONObject m = type.getJSONObject("message");
            if (m.optBoolean("is_outgoing")) continue;
            String text = textOf(m.optJSONObject("content"));
            if (CallLine.TRAFFIC.matcher(captionOf(m.optJSONObject("content"))).find()) continue;     // a call going on, maybe on another phone
            boolean mine = owned.contains(chat), silent = n.optBoolean("is_silent");
            boolean ask = mine && text.startsWith(ASK_MARK) && !m.isNull("reply_markup");
            if (ask) { ask(c, chat, n.getInt("id"), m, text, silent); continue; }
            String scope = scope(c);
            if (scope.equals("asks") || (scope.equals("crew") && !mine)) continue;
            if (mine && (silent || chatter(text))) continue;
            Line l = new Line(); l.messageId = m.getLong("id"); l.text = text.length() > 400 ? text.substring(0, 400) + "…" : text;
            l.when = m.optLong("date") * 1000;
            lines.computeIfAbsent(chat, k -> new LinkedHashMap<>()).put(n.getInt("id"), l);
            redraw = true; alert |= !silent;
        }
        if (redraw) messages(c, chat, alert);
    }

    /** A request whose buttons are gone is settled (answered on another device, or in words). */
    static synchronized void edited(JSONObject u) {
        if (!u.isNull("reply_markup")) return;
        long id = u.optLong("message_id"), chat = u.optLong("chat_id");
        Integer hit = null;
        for (Map.Entry<Integer, Ask> e : asks.entrySet()) if (e.getValue().messageId == id && e.getValue().chatId == chat) hit = e.getKey();
        if (hit != null) remove(TdCore.app(), chat, hit);
    }

    /** @return true when the chat's message notification has to be drawn again */
    private static boolean remove(Context c, long chat, int id) {
        Ask a = asks.remove(id);
        if (a != null) { NotificationManagerCompat.from(c).cancel(tag(a.chatId, a.messageId), 2); return false; }
        LinkedHashMap<Integer, Line> l = lines.get(chat);
        return l != null && l.remove(id) != null;
    }

    private static boolean chatter(String text) {
        for (String s : CHATTER) if (text.startsWith(s)) return true;
        return false;
    }

    private static String captionOf(JSONObject c) {
        JSONObject t = c == null ? null : c.optJSONObject("text"); if (t == null && c != null) t = c.optJSONObject("caption");
        return t == null ? "" : t.optString("text").trim();
    }
    static String textOf(JSONObject c) {
        if (c == null) return "New message";
        String s = captionOf(c);
        String label;
        switch (c.optString("@type")) {
            case "messageText": return s.isEmpty() ? "New message" : s;
            case "messagePhoto": label = "📷 Photo"; break;
            case "messageVideo": label = "🎬 Video"; break;
            case "messageVoiceNote": label = "🎤 Voice message"; break;
            case "messageDocument": { JSONObject d = c.optJSONObject("document"); label = "📎 " + (d == null ? "File" : d.optString("file_name", "File")); break; }
            case "messageSticker": label = "Sticker"; break;
            default: label = "New message";
        }
        return s.isEmpty() ? label : label + " · " + s;
    }

    private static String name(long chat) { String t = titles.get(chat); return t == null || t.isEmpty() ? "Aircrew Go" : t; }
    /** "Leon - The Vanguard" → "Leon" */
    private static String shortName(long chat) { String t = name(chat); int i = t.indexOf(" - "); return i > 0 ? t.substring(0, i) : t; }
    /** the agent as Android's call notification shows it */
    static synchronized Person person(long chat, String name) {
        Bitmap face = avatar(photos.get(chat));
        return new Person.Builder().setName(name.isEmpty() ? shortName(chat) : name).setImportant(true)
            .setIcon(face == null ? null : IconCompat.createWithBitmap(face)).build();
    }
    static String tag(long chat, long message) { return "ask:" + chat + ":" + message; }

    private static void ask(Context c, long chat, int id, JSONObject m, String text, boolean silent) throws JSONException {
        String[] ls = text.split("\n");
        String head = ls[0], title = head.substring(Math.max(0, head.indexOf(" · ") + 3));
        boolean yes = head.startsWith(ASK_MARK + "yes");
        StringBuilder body = new StringBuilder(title);
        for (int i = 1; i < ls.length; i++) {
            if (ls[i].trim().isEmpty()) continue;
            body.append('\n').append(ls[i].startsWith("👉 ") ? "Yes sends: “" + ls[i].substring(3) + "”" : ls[i]);
        }
        long msg = m.getLong("id");
        Ask a = new Ask(); a.chatId = chat; a.messageId = msg; asks.put(id, a);
        NotificationCompat.Builder b = base(c, CH_ASKS, chat, msg)
            .setContentTitle(shortName(chat) + (yes ? " needs your yes" : " needs your answer"))
            .setContentText(title)
            .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
            .setWhen(m.optLong("date") * 1000).setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH);
        String yesData = button(m, "✅"), noData = button(m, "⏸");
        if (yesData != null) b.addAction(press(c, "Yes", chat, msg, yesData, "Sent: yes"));
        b.addAction(reply(c, chat, msg, true));
        if (noData != null) b.addAction(press(c, "Not now", chat, msg, noData, "Put aside"));
        post(c, tag(chat, msg), 2, b, !silent);
        TdCore.log("notify: request " + msg);
    }

    /** callback data (base64, as TDLib gives and takes it) of the button whose text starts with `mark` */
    private static String button(JSONObject m, String mark) {
        JSONObject rm = m.optJSONObject("reply_markup");
        JSONArray rows = rm == null ? null : rm.optJSONArray("rows");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONArray row = rows.optJSONArray(i);
            for (int j = 0; row != null && j < row.length(); j++) {
                JSONObject btn = row.optJSONObject(j), t = btn == null ? null : btn.optJSONObject("type");
                if (t != null && btn.optString("text").startsWith(mark) && t.has("data")) return t.optString("data");
            }
        }
        return null;
    }

    private static void messages(Context c, long chat, boolean alert) {
        LinkedHashMap<Integer, Line> all = lines.get(chat);
        String tag = "chat:" + chat;
        if (all == null || all.isEmpty()) { lines.remove(chat); NotificationManagerCompat.from(c).cancel(tag, 1); return; }
        Bitmap face = avatar(photos.get(chat));
        Person agent = new Person.Builder().setName(name(chat)).setKey(tag).setIcon(face == null ? null : IconCompat.createWithBitmap(face)).build();
        NotificationCompat.MessagingStyle style = new NotificationCompat.MessagingStyle(new Person.Builder().setName("You").build());
        int skip = all.size() - MAX_LINES, i = 0; Line last = null;
        for (Line l : all.values()) { last = l; if (i++ >= skip) style.addMessage(l.text, l.when, agent); }
        NotificationCompat.Builder b = base(c, CH_MESSAGES, chat, last.messageId).setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE).setNumber(all.size())
            .addAction(reply(c, chat, last.messageId, false))
            .addAction(action(c, "Mark as read", ActionReceiver.READ, chat, last.messageId, null, null, false));
        post(c, tag, 1, b, alert);
    }

    private static NotificationCompat.Builder base(Context c, String channel, long chat, long message) {
        Intent open = new Intent(c, MainActivity.class).setAction("chat.aircrew.go.OPEN")
            .setData(Uri.parse("aircrew-go://chat/" + chat + "/" + message))     // makes every PendingIntent its own
            .putExtra("chatId", chat).putExtra("messageId", message)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        NotificationCompat.Builder b = new NotificationCompat.Builder(c, channel)
            .setSmallIcon(R.drawable.ic_stat_go).setColor(0xFF00B4A4)
            .setContentIntent(PendingIntent.getActivity(c, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setAutoCancel(true);
        Bitmap face = avatar(photos.get(chat));
        if (face != null) b.setLargeIcon(face);
        return b;
    }

    private static NotificationCompat.Action press(Context c, String label, long chat, long msg, String data, String done) {
        return action(c, label, ActionReceiver.PRESS, chat, msg, data, done, true);
    }
    private static NotificationCompat.Action action(Context c, String label, String what, long chat, long msg, String data, String done, boolean unlock) {
        Intent i = new Intent(c, ActionReceiver.class).setAction(what)
            .setData(Uri.parse("aircrew-go://" + what + "/" + chat + "/" + msg + "/" + Uri.encode(label)))
            .putExtra("chatId", chat).putExtra("messageId", msg).putExtra("data", data).putExtra("done", done);
        PendingIntent p = PendingIntent.getBroadcast(c, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Action.Builder(0, label, p).setAuthenticationRequired(unlock).setShowsUserInterface(false).build();
    }
    /** What I write here is an order to an agent: like the buttons, only on an unlocked phone. */
    private static NotificationCompat.Action reply(Context c, long chat, long msg, boolean ask) {
        Intent i = new Intent(c, ActionReceiver.class).setAction(ActionReceiver.REPLY)
            .setData(Uri.parse("aircrew-go://reply/" + chat + "/" + msg))
            .putExtra("chatId", chat).putExtra("messageId", msg).putExtra("ask", ask);
        int mutable = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;       // Android fills the text in
        PendingIntent p = PendingIntent.getBroadcast(c, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | mutable);
        return new NotificationCompat.Action.Builder(0, "Reply", p).setAuthenticationRequired(true)
            .addRemoteInput(new RemoteInput.Builder(REPLY_KEY).setLabel("Message…").build())
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY).setShowsUserInterface(false).build();
    }

    /** Several at once = one sound: whatever comes within 4 s of the last sound stays quiet. */
    private static void post(Context c, String tag, int id, NotificationCompat.Builder b, boolean alert) {
        long now = SystemClock.elapsedRealtime();
        boolean sound = alert && now - lastAlert > 4000;
        if (sound) lastAlert = now;
        b.setSilent(!sound);
        show(c, tag, id, b.build());
    }
    private static void show(Context c, String tag, int id, Notification n) {
        try { NotificationManagerCompat.from(c).notify(tag, id, n); } catch (SecurityException e) { TdCore.log("notify: not allowed by Android"); }
    }

    // ---- after a button on a notification --------------------------------------------------------------------------
    static synchronized void pressed(Context c, long chat, long msg, String done) {
        show(c, tag(chat, msg), 2, base(c, CH_ASKS, chat, msg).setContentTitle(name(chat)).setContentText(done)
            .setSilent(true).setTimeoutAfter(5000).build());
    }
    static synchronized void replied(Context c, long chat, long msg, boolean ask, String text) {
        if (ask) { pressed(c, chat, msg, "You: " + text); return; }
        lines.remove(chat);
        show(c, "chat:" + chat, 1, base(c, CH_MESSAGES, chat, msg).setContentTitle(name(chat)).setContentText("You: " + text)
            .setSilent(true).setTimeoutAfter(5000).build());
    }
    /** Telegram's answer to a request sent from a notification: only a failure is worth a word. */
    static synchronized void answer(JSONObject r) {
        if (!"error".equals(r.optString("@type"))) return;
        String[] x = r.optString("@extra").split(":");            // native:<what>:<chat>:<message>
        TdCore.log("notify: " + (x.length > 1 ? x[1] : "?") + " failed: " + r.optString("message"));
        Context c = TdCore.app();
        if (c == null || x.length < 4 || x[1].equals("read")) return;
        long chat = Long.parseLong(x[2]), msg = Long.parseLong(x[3]);
        // a bot that is slow to confirm a button still got it
        if (x[1].equals("press") && r.optString("message").contains("TIMEOUT")) return;
        show(c, tag(chat, msg), 2, base(c, CH_ASKS, chat, msg).setContentTitle("Not sent to " + name(chat))
            .setContentText("Tap to open the chat and try again").build());
    }

    private static Bitmap avatar(String path) {
        if (path == null) return null;
        Bitmap src = BitmapFactory.decodeFile(path); if (src == null) return null;
        int s = Math.min(src.getWidth(), src.getHeight());
        Bitmap out = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        new Canvas(out).drawCircle(s / 2f, s / 2f, s / 2f, p);
        return out;
    }
}
