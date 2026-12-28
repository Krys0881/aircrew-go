package chat.aircrew.go;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import androidx.core.app.RemoteInput;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The buttons on a notification: Yes / Not now (press the agent's own button), Reply, Mark as read. */
public class ActionReceiver extends BroadcastReceiver {
    static final String PRESS = "press", REPLY = "reply", READ = "read";

    @Override
    public void onReceive(Context c, Intent i) {
        long chat = i.getLongExtra("chatId", 0), msg = i.getLongExtra("messageId", 0);
        if (chat == 0 || i.getAction() == null) return;
        TdCore.start(c, false, null);                       // the process may have been started just for this tap
        try {
            switch (i.getAction()) {
                case PRESS: {
                    String data = i.getStringExtra("data"); if (data == null) return;
                    TdCore.sendWhenReady(new JSONObject().put("@type", "getCallbackQueryAnswer").put("chat_id", chat).put("message_id", msg)
                        .put("payload", new JSONObject().put("@type", "callbackQueryPayloadData").put("data", data))
                        .put("@extra", extra(PRESS, chat, msg)).toString());
                    Notifier.pressed(c, chat, msg, i.getStringExtra("done"));
                    break;
                }
                case REPLY: {
                    Bundle in = RemoteInput.getResultsFromIntent(i);
                    CharSequence t = in == null ? null : in.getCharSequence(Notifier.REPLY_KEY);
                    if (t == null || t.toString().trim().isEmpty()) return;
                    boolean ask = i.getBooleanExtra("ask", false);
                    JSONObject r = new JSONObject().put("@type", "sendMessage").put("chat_id", chat)
                        .put("input_message_content", new JSONObject().put("@type", "inputMessageText")
                            .put("text", new JSONObject().put("@type", "formattedText").put("text", t.toString())))
                        .put("@extra", extra(REPLY, chat, msg));
                    if (ask) r.put("reply_to", new JSONObject().put("@type", "inputMessageReplyToMessage").put("message_id", msg));
                    TdCore.sendWhenReady(r.toString());
                    if (!ask) read(chat, msg);
                    Notifier.replied(c, chat, msg, ask, t.toString());
                    break;
                }
                case READ: read(chat, msg); break;
                default:
            }
            TdCore.log("notify: button " + i.getAction());
        } catch (JSONException e) { TdCore.log("notify: " + e.getMessage()); }
    }

    private static void read(long chat, long msg) throws JSONException {
        TdCore.sendWhenReady(new JSONObject().put("@type", "viewMessages").put("chat_id", chat).put("message_ids", new JSONArray().put(msg))
            .put("source", new JSONObject().put("@type", "messageSourceNotification")).put("force_read", true)
            .put("@extra", extra(READ, chat, msg)).toString());
    }
    private static String extra(String what, long chat, long msg) { return "native:" + what + ":" + chat + ":" + msg; }
}
