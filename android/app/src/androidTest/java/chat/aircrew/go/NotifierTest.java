package chat.aircrew.go;

import static org.junit.Assert.*;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.service.notification.StatusBarNotification;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.lang.reflect.Method;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Notifications from made-up TDLib updates (no login needed). ONLY on the emulator, a real phone may be plugged in:
 *   adb -s emulator-5554 install -r -t <both apks>; adb -s emulator-5554 shell pm grant chat.aircrew.go android.permission.POST_NOTIFICATIONS
 *   adb -s emulator-5554 shell am instrument -w chat.aircrew.go.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4.class)
public class NotifierTest {
    private static final long ADA = 700, HUMAN = 800;
    private Context c;
    private NotificationManager nm;

    private static void td(String json) throws Exception {
        Method m = TdCore.class.getDeclaredMethod("look", String.class); m.setAccessible(true); m.invoke(null, json);
    }
    private static String group(long chat, String added, String removed) {
        return "{\"@type\":\"updateNotificationGroup\",\"notification_group_id\":1,\"chat_id\":" + chat + ",\"added_notifications\":[" + added + "],\"removed_notification_ids\":[" + removed + "]}";
    }
    private static String note(int id, long msg, boolean silent, String text, String buttons) {
        return "{\"@type\":\"notification\",\"id\":" + id + ",\"date\":1798470000,\"is_silent\":" + silent + ",\"type\":{\"@type\":\"notificationTypeNewMessage\",\"message\":{\"@type\":\"message\",\"id\":" + msg
            + ",\"date\":1798470000,\"is_outgoing\":false,\"content\":{\"@type\":\"messageText\",\"text\":{\"@type\":\"formattedText\",\"text\":\"" + text + "\"}}" + (buttons == null ? "" : ",\"reply_markup\":" + buttons) + "}}}";
    }
    private static String btn(String t, String d) { return "{\"text\":\"" + t + "\",\"type\":{\"@type\":\"inlineKeyboardButtonTypeCallback\",\"data\":\"" + d + "\"}}"; }
    private static final String KB = "{\"@type\":\"replyMarkupInlineKeyboard\",\"rows\":[[" + btn("✅ Yes", "eWVz") + "," + btn("✏️ Edit", "ZQ==") + "],[" + btn("⏸ Not now", "bm8=") + "]]}";
    private static final String ASK = "🙋 Needs your yes · New index on the license table\\n03:30, can be dropped again\\n👉 yes, build the index tonight";

    private Notification find(String tag) throws Exception {
        for (int i = 0; i < 20; i++) { for (StatusBarNotification s : nm.getActiveNotifications()) if (tag.equals(s.getTag())) return s.getNotification(); Thread.sleep(50); }
        return null;
    }
    private boolean gone(String tag) throws Exception {
        for (int i = 0; i < 40; i++) { boolean hit = false; for (StatusBarNotification s : nm.getActiveNotifications()) hit |= tag.equals(s.getTag()); if (!hit) return true; Thread.sleep(50); }
        return false;
    }
    private static String title(Notification n) { return String.valueOf(n.extras.getCharSequence(Notification.EXTRA_TITLE)); }
    private static String labels(Notification n) { StringBuilder b = new StringBuilder(); if (n.actions != null) for (Notification.Action a : n.actions) b.append(a.title).append('|'); return b.toString(); }

    @Before public void up() throws Exception {
        c = InstrumentationRegistry.getInstrumentation().getTargetContext(); nm = c.getSystemService(NotificationManager.class);
        TdCore.start(c, false, null); TdCore.visible = false; Notifier.channels(c); nm.cancelAll(); Notifier.save(c, true, "crew");
        td("{\"@type\":\"updateUser\",\"user\":{\"@type\":\"user\",\"id\":700,\"type\":{\"@type\":\"userTypeBot\",\"can_be_edited\":true}}}");
        td("{\"@type\":\"updateNewChat\",\"chat\":{\"@type\":\"chat\",\"id\":700,\"title\":\"Ada - The Architect\"}}");
        td("{\"@type\":\"updateNewChat\",\"chat\":{\"@type\":\"chat\",\"id\":800,\"title\":\"Luca\"}}");
        assertTrue("allow notifications first", Notifier.allowed(c));
    }
    @After public void down() { nm.cancelAll(); Notifier.save(c, false, "crew"); }

    @Test public void request() throws Exception {
        td(group(ADA, note(1, 11, false, ASK, KB), ""));
        Notification n = find("ask:700:11"); assertNotNull(n);
        assertEquals("Ada needs your yes", title(n)); assertEquals("Yes|Reply|Not now|", labels(n)); assertEquals("asks", n.getChannelId());
        String big = String.valueOf(n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
        assertTrue(big, big.contains("New index on the license table") && big.contains("can be dropped again") && big.contains("Yes sends: “yes, build the index tonight”"));
        if (android.os.Build.VERSION.SDK_INT >= 31) for (Notification.Action a : n.actions) assertTrue(a.title + " needs an unlocked phone", a.isAuthenticationRequired());
        td("{\"@type\":\"updateMessageEdited\",\"chat_id\":700,\"message_id\":11,\"edit_date\":1,\"reply_markup\":" + KB + "}");
        assertNotNull("still open", find("ask:700:11"));
        td("{\"@type\":\"updateMessageEdited\",\"chat_id\":700,\"message_id\":11,\"edit_date\":2}");
        assertTrue("settled elsewhere", gone("ask:700:11"));
    }
    @Test public void severalRequestsAndRead() throws Exception {
        td(group(ADA, note(1, 11, false, ASK, KB) + "," + note(2, 12, false, ASK.replace("yes ·", "answer ·").replace("👉", "x"), "{\"rows\":[[" + btn("⏸ Not now", "bm8=") + "]]}"), ""));
        assertNotNull(find("ask:700:11")); Notification q = find("ask:700:12"); assertNotNull(q);
        assertEquals("Ada needs your answer", title(q)); assertEquals("Reply|Not now|", labels(q));
        td(group(ADA, "", "1")); assertTrue(gone("ask:700:11")); assertNotNull(find("ask:700:12"));
    }
    @Test public void answersNotChatter() throws Exception {
        td(group(ADA, note(3, 13, false, "⏳ working… · X · 1 min", null) + "," + note(4, 14, false, "💡 next idea", KB) + "," + note(5, 15, true, "quiet note", null), ""));
        assertNull(find("chat:700"));
        td(group(ADA, note(6, 16, false, "Done: it works", null), "")); td(group(ADA, note(7, 17, false, "And more", null), ""));
        Thread.sleep(500);                                                // Android shows the update a moment later
        Notification n = find("chat:700"); assertNotNull(n); assertEquals("Reply|Mark as read|", labels(n)); assertEquals("messages", n.getChannelId());
        assertEquals(2, n.extras.getParcelableArray(Notification.EXTRA_MESSAGES).length);
        td(group(ADA, "", "6,7")); assertTrue("read on the Mac clears the phone", gone("chat:700"));
    }
    @Test public void scopes() throws Exception {
        td(group(HUMAN, note(8, 18, false, "Hi", null), "")); assertNull("crew: people stay out", find("chat:800"));
        Notifier.save(c, true, "all"); td(group(HUMAN, note(9, 19, false, "Hi", null), "")); assertNotNull(find("chat:800"));
        td(group(HUMAN, note(10, 20, false, ASK, KB), "")); assertNull("nobody else can fake a request", find("ask:800:20"));
        td(group(HUMAN, "", "9,10"));
        Notifier.save(c, true, "asks"); td(group(ADA, note(11, 21, false, "Done", null), "")); assertNull(find("chat:700"));
        TdCore.visible = true; td(group(ADA, note(12, 22, false, ASK, KB), "")); assertNull("on screen: quiet", find("ask:700:22")); TdCore.visible = false;
        Notifier.save(c, false, "crew"); td(group(ADA, note(13, 23, false, ASK, KB), "")); assertNull("switched off", find("ask:700:23"));
    }
    private java.io.File[] share(android.net.Uri u) throws Exception {
        java.io.File dir = new java.io.File(c.getCacheDir(), "outgoing"); java.io.File[] old = dir.listFiles(); if (old != null) for (java.io.File f : old) f.delete();
        c.startActivity(new android.content.Intent(android.content.Intent.ACTION_SEND).setClass(c, MainActivity.class).setType("image/png")
            .putExtra(android.content.Intent.EXTRA_STREAM, u).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION));
        java.io.File[] now = null;                                        // Android itself turns the stream into clip data
        for (int k = 0; k < 24 && (now == null || now.length == 0); k++) { Thread.sleep(250); now = dir.listFiles(); }
        Thread.sleep(300); return now == null ? new java.io.File[0] : now;
    }
    /** "Share" from another app: the app keeps its own copy, and never gives out its private files that way. */
    @Test public void sharedFile() throws Exception {
        android.content.ContentValues v = new android.content.ContentValues(); v.put("_display_name", "gallery pic.png"); v.put("mime_type", "image/png");
        android.net.Uri pic = c.getContentResolver().insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v); assertNotNull(pic);
        try (java.io.OutputStream o = c.getContentResolver().openOutputStream(pic)) { o.write(new byte[5000]); }
        java.io.File[] got = share(pic); c.getContentResolver().delete(pic, null, null);
        assertEquals(1, got.length); assertEquals(5000, got[0].length()); assertTrue(got[0].getName(), got[0].getName().endsWith("_gallery pic.png"));
        java.io.File own = new java.io.File(c.getCacheDir(), "private.png"); try (java.io.FileOutputStream o = new java.io.FileOutputStream(own)) { o.write(new byte[10]); }
        assertEquals("own files stay private", 0, share(androidx.core.content.FileProvider.getUriForFile(c, c.getPackageName() + ".fileprovider", own)).length);
    }
    /** For a picture: am instrument -e look 1 -e class chat.aircrew.go.NotifierTest#look …, then open the shade and take a screenshot. */
    @Test public void look() throws Exception {
        if (InstrumentationRegistry.getArguments().getString("look") == null) return;
        td(group(ADA, note(15, 25, false, ASK, KB), "")); Thread.sleep(300);
        td(group(ADA, note(16, 26, false, "Done: the index is built.\\nIt took 11 minutes.", null), "")); Thread.sleep(12000);
    }
    @Test public void pressing() throws Exception {
        td(group(ADA, note(14, 24, false, ASK, KB), "")); Notification n = find("ask:700:24"); assertNotNull(n);
        n.actions[0].actionIntent.send(); Thread.sleep(700);
        Notification after = find("ask:700:24"); assertNotNull(after); assertEquals("Sent: yes", String.valueOf(after.extras.getCharSequence(Notification.EXTRA_TEXT)));
        td("{\"@type\":\"error\",\"code\":400,\"message\":\"MESSAGE_ID_INVALID\",\"@extra\":\"native:press:700:24\"}"); Thread.sleep(300);
        assertEquals("Not sent to Ada - The Architect", title(find("ask:700:24")));
    }
}
