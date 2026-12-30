package chat.aircrew.go;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;
import org.drinkless.tdlib.JsonClient;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The ONE TDLib client of this process, with or without a screen (0.6.0).
 *
 * Until 0.5.8 the client belonged to the page: no page, no Telegram. Now the connection lives here, so the
 * foreground service can keep it (KeepAliveService) and notifications work while the app is closed (Notifier).
 * The page is a guest: it attaches (TdJsonPlugin), gets every TDLib event, and may come and go.
 * The start parameters arrive from the page once and are kept, so TDLib can also start without it (phone restart).
 */
final class TdCore {
    static final String PREFS = "aircrew-go";
    private static final String PARAMS = "tdParams";
    private static Context app;
    private static int clientId = -1;
    private static Thread receiver;
    private static volatile TdJsonPlugin page;     // the live WebView bridge, or null
    static volatile boolean visible;               // the app is on screen
    private static volatile boolean ready;         // logged in and running
    private static volatile String connection = "";
    private static final List<String> waiting = new ArrayList<>();   // requests to send once TDLib is ready

    /** tests only: gets what would go to Telegram */
    static volatile java.util.function.Consumer<String> wire;

    private TdCore() {}

    static Context app() { return app; }
    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    static String connection() { return connection; }
    static synchronized int client() { return clientId; }

    static void attach(TdJsonPlugin p) { page = p; }
    static TdJsonPlugin page() { return page; }
    static void detach(TdJsonPlugin p) { if (page == p) page = null; }

    /** Start TDLib if it isn't running. Returns true when an already running client is reused. */
    static synchronized boolean start(Context c, boolean fresh, String params) {
        if (app == null) app = c.getApplicationContext();
        if (params != null) prefs(app).edit().putString(PARAMS, params).apply();
        boolean reused = clientId >= 0 && !fresh;
        if (!reused) {
            JsonClient.execute("{\"@type\":\"setLogVerbosityLevel\",\"new_verbosity_level\":1}");
            ready = false;
            clientId = JsonClient.createClientId();
            // TDLib only starts working for a client after its first request
            JsonClient.send(clientId, "{\"@type\":\"getOption\",\"name\":\"version\"}");
        }
        if (receiver == null || !receiver.isAlive()) {
            receiver = new Thread(TdCore::receive, "tdlib-receive");
            receiver.setDaemon(true);
            receiver.start();
        }
        return reused;
    }

    /** Can TDLib start without the page? (false before the first login of this version) */
    static boolean canStartAlone(Context c) { return prefs(c).contains(PARAMS); }

    static void send(String json) {
        int id = client();
        if (id >= 0) JsonClient.send(id, json);
    }

    /** Send now, or as soon as TDLib is logged in and running (a notification button can wake a dead process). */
    static void sendWhenReady(String json) {
        java.util.function.Consumer<String> w = wire;
        if (w != null) { w.accept(json); return; }
        synchronized (waiting) {
            if (!ready) { waiting.add(json); return; }
        }
        send(json);
    }

    private static void receive() {
        while (!Thread.currentThread().isInterrupted()) {
            String s = JsonClient.receive(1.0);
            if (s == null) continue;
            boolean mine = false;
            try { mine = look(s); } catch (JSONException | RuntimeException e) { log("core: " + e.getClass().getSimpleName()); }
            TdJsonPlugin p = page;
            if (!mine && p != null) p.event(s);
        }
    }

    private static String typeOf(String s) {
        if (!s.startsWith("{\"@type\":\"")) return "";
        int end = s.indexOf('"', 10);
        return end < 0 ? "" : s.substring(10, end);
    }

    /** What the native side needs from the stream. true = an answer to one of its own requests, not for the page. */
    private static boolean look(String s) throws JSONException {
        switch (typeOf(s)) {
            case "updateAuthorizationState": {
                String st = new JSONObject(s).getJSONObject("authorization_state").getString("@type");
                if (st.equals("authorizationStateWaitTdlibParameters")) sendParams();
                ready = st.equals("authorizationStateReady");
                if (ready) {
                    Notifier.applyOptions();
                    List<String> go;
                    synchronized (waiting) { go = new ArrayList<>(waiting); waiting.clear(); }
                    for (String r : go) send(r);
                }
                if (st.equals("authorizationStateClosed") && page == null) synchronized (TdCore.class) { clientId = -1; }
                return false;
            }
            case "updateConnectionState":
                connection = new JSONObject(s).getJSONObject("state").getString("@type");
                return false;
            case "updateNewChat": Notifier.chat(new JSONObject(s).getJSONObject("chat")); return false;
            case "updateChatTitle": { JSONObject u = new JSONObject(s); Notifier.title(u.getLong("chat_id"), u.optString("title")); return false; }
            case "updateChatPhoto": { JSONObject u = new JSONObject(s); Notifier.photo(u.getLong("chat_id"), u.optJSONObject("photo")); return false; }
            case "updateFile":
                if (s.contains("\"is_downloading_completed\":true")) { JSONObject u = new JSONObject(s); Notifier.file(u.getJSONObject("file")); CallLine.update(u); }
                return false;
            case "updateNewMessage": case "updateMessageSendSucceeded": case "updateMessageSendFailed":
                if (CallLine.active()) CallLine.update(new JSONObject(s));
                return false;
            case "updateUser": if (s.contains("\"userTypeBot\"")) Notifier.bot(new JSONObject(s).getJSONObject("user")); return false;
            case "updateNotificationGroup": Notifier.group(new JSONObject(s)); return false;
            case "updateMessageEdited": Notifier.edited(new JSONObject(s)); return false;
            default:
                if (!s.contains("\"@extra\":\"native:")) return false;
                if (s.contains("\"@extra\":\"native:call:")) CallLine.answer(new JSONObject(s)); else Notifier.answer(new JSONObject(s));
                return true;
        }
    }

    private static void sendParams() throws JSONException {
        String saved = prefs(app).getString(PARAMS, null);
        if (saved == null) { log("core: no start parameters yet"); return; }
        JSONObject p = new JSONObject(saved);
        String dir = app.getFilesDir().getAbsolutePath();
        p.put("@type", "setTdlibParameters");
        p.put("database_directory", dir + "/tdlib");
        p.put("files_directory", dir + "/tdfiles");
        send(p.toString());
    }

    /** One line for the diagnostics log of the page (no message text, ever). */
    static void log(String line) {
        android.util.Log.i("AircrewGo", line);
        TdJsonPlugin p = page;
        if (p != null) p.line(line);
    }
}
