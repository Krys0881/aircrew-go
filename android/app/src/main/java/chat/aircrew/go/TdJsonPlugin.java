package chat.aircrew.go;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.database.Cursor;
import android.media.MediaRecorder;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.webkit.MimeTypeMap;
import androidx.activity.result.ActivityResult;
import androidx.core.content.FileProvider;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.drinkless.tdlib.JsonClient;
import org.json.JSONObject;

/**
 * The page's bridge to TDLib and Android. TDLib itself lives in TdCore (one client per process, since 0.6.0 also
 * without a page); every response/update reaches JS as a raw JSON string (event "td"), the JS shim (src/td.ts)
 * routes by @client_id and @extra. Android may recreate the WebView/bridge while the process lives on: events
 * always go to the live instance (0.5.3).
 */
@CapacitorPlugin(name = "TdJson", permissions = {
    @Permission(alias = "notifications", strings = { "android.permission.POST_NOTIFICATIONS" }),
    @Permission(alias = "mic", strings = { Manifest.permission.RECORD_AUDIO }) })
public class TdJsonPlugin extends Plugin {
    private final ExecutorService files = Executors.newSingleThreadExecutor();

    @Override
    public void load() {
        TdCore.attach(this);
        TdCore.visible = true;
        registerNetworkWatch();
        Notifier.channels(getContext());
        KeepAliveService.sync(getContext());
        files.execute(this::cleanOutgoing);
        handleIntent(getActivity().getIntent());
    }
    // start/stop, not resume/pause: next to another app on the unfolded screen Aircrew Go is still visible
    @Override protected void handleOnStart() { super.handleOnStart(); TdCore.visible = true; }
    @Override protected void handleOnStop() { super.handleOnStop(); TdCore.visible = false; }
    @Override protected void handleOnDestroy() { stopRecorder(true); TdCore.detach(this); super.handleOnDestroy(); }
    @Override protected void handleOnNewIntent(Intent i) { super.handleOnNewIntent(i); handleIntent(i); }

    /** a TDLib event for the page */
    void event(String json) {
        JSObject ev = new JSObject();
        ev.put("json", json);
        notifyListeners("td", ev);
    }
    /** a diagnostics line for the page's ring log */
    void line(String line) {
        JSObject ev = new JSObject();
        ev.put("line", line);
        notifyListeners("net", ev, true);
    }

    // ---- 0.5.4: tell TDLib about network changes the moment Android reports them -------------------------------
    // Chris: "Connecting…" for a while after every app switch. Samsung blocks a backgrounded app's network while
    // the process lives; TDLib keeps failing, its retry backoff grows, and after returning the next retry is far
    // away. TDLib docs: setNetworkType "forces all network connections to reopen … must be called whenever the
    // network is changed". The WebView's online/offline events don't fire reliably, so do it natively:
    // default-network callback → on UNBLOCKED (app back in front) / new network / type change → setNetworkType.
    private static ConnectivityManager.NetworkCallback netWatch;
    private static String lastType = null;          // last type sent (or seen at registration)

    private void registerNetworkWatch() {
        synchronized (TdJsonPlugin.class) { if (netWatch != null) return; }
        ConnectivityManager cm = (ConnectivityManager) getContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) { nudge(typeOf(cm, n), "network available", lastType == null); }
            @Override public void onLost(Network n) { nudge("networkTypeNone", "network lost", false); }
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                String t = typeOf(c);
                if (lastType != null && !t.equals(lastType) && !"networkTypeNone".equals(lastType)) nudge(t, "network type changed", false);
            }
            @Override public void onBlockedStatusChanged(Network n, boolean blocked) {
                if (blocked) emit("net: Android BLOCKED the app's network (background)");
                // log only: measured on the emulator, TDLib starts reconnecting by itself on resume (~1.7–2.1 s);
                // a setNetworkType at/after the unblock RESTARTS that attempt (median 4.3 s). JS rescues if stuck.
                else emit("net: Android UNBLOCKED the app's network");
            }
        };
        try {
            cm.registerDefaultNetworkCallback(cb);
            synchronized (TdJsonPlugin.class) { netWatch = cb; }
        } catch (RuntimeException e) { emit("net: watch not available: " + e.getMessage()); }
    }

    private static String typeOf(ConnectivityManager cm, Network n) {
        return typeOf(cm.getNetworkCapabilities(n));
    }
    private static String typeOf(NetworkCapabilities c) {
        if (c == null) return "networkTypeOther";
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "networkTypeWiFi";
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) ? "networkTypeMobile" : "networkTypeMobileRoaming";
        return "networkTypeOther";
    }

    /** setNetworkType straight into the shared TDLib client. initial=true only records the type (no reconnect at start). */
    private static void nudge(String type, String reason, boolean initial) {
        lastType = type;
        if (initial) { emit("net: watching (" + type.replace("networkType", "") + ")"); return; }
        if (TdCore.client() < 0) return;
        TdCore.send("{\"@type\":\"setNetworkType\",\"type\":{\"@type\":\"" + type + "\"}}");
        emit("net: setNetworkType " + type.replace("networkType", "") + " (" + reason + ")");
    }

    private static void emit(String line) { TdCore.log(line); }

    /** params = setTdlibParameters without the folders (JS owns the app identity); kept so TDLib can start alone. */
    @PluginMethod
    public void create(PluginCall call) {
        boolean fresh = Boolean.TRUE.equals(call.getBoolean("fresh", false));   // e.g. after authorizationStateClosed
        TdCore.attach(this);
        boolean reused = TdCore.start(getContext(), fresh, call.getString("params"));
        JSObject r = new JSObject();
        r.put("clientId", TdCore.client());
        r.put("reused", reused);
        r.put("connection", TdCore.connection());
        r.put("filesDir", getContext().getFilesDir().getAbsolutePath());
        r.put("cacheDir", getContext().getCacheDir().getAbsolutePath());
        call.resolve(r);
    }

    @PluginMethod
    public void send(PluginCall call) {
        Integer id = call.getInt("clientId");
        String json = call.getString("json");
        if (id == null || json == null) { call.reject("clientId and json are required"); return; }
        JsonClient.send(id, json);
        call.resolve();
    }

    // ---- 0.5.7: is a hardware (e.g. Bluetooth) keyboard connected? JS then keeps the message box focused --------
    // Chris: with his BT keyboard he wants to just type, without tapping the message box. Without a keyboard nothing
    // changes (auto-focus would pop up the on-screen keyboard). The manifest's configChanges include keyboard|
    // keyboardHidden, so (dis)connecting a keyboard arrives here instead of recreating the activity.
    private static boolean hardwareKeyboard(Configuration c) {
        return c.keyboard == Configuration.KEYBOARD_QWERTY && c.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO;
    }

    @PluginMethod
    public void keyboard(PluginCall call) {
        JSObject r = new JSObject();
        r.put("hardware", hardwareKeyboard(getContext().getResources().getConfiguration()));
        call.resolve(r);
    }

    @Override
    protected void handleOnConfigurationChanged(Configuration c) {
        super.handleOnConfigurationChanged(c);
        JSObject ev = new JSObject();
        ev.put("hardware", hardwareKeyboard(c));
        notifyListeners("keyboard", ev, true);
    }

    @PluginMethod
    public void execute(PluginCall call) {
        String json = call.getString("json");
        if (json == null) { call.reject("json is required"); return; }
        JSObject r = new JSObject();
        r.put("json", JsonClient.execute(json));
        call.resolve(r);
    }

    /** Open a downloaded TDLib file with the matching Android app (APK -> system installer). */
    @PluginMethod
    public void openFile(PluginCall call) {
        String path = call.getString("path");
        String mime = call.getString("mime", "*/*");
        if (path == null) { call.reject("path is required"); return; }
        File f = new File(path);
        if (!f.exists()) { call.reject("file not found"); return; }
        Context ctx = getContext();
        boolean apk = "application/vnd.android.package-archive".equals(mime) || path.endsWith(".apk");
        if (apk && Build.VERSION.SDK_INT >= 26 && !ctx.getPackageManager().canRequestPackageInstalls()) {
            Intent s = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.getPackageName()));
            s.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(s);
            JSObject r = new JSObject();
            r.put("needsPermission", true);
            call.resolve(r);
            return;
        }
        Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", f);
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(uri, apk ? "application/vnd.android.package-archive" : mime);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            ctx.startActivity(i);
            call.resolve();
        } catch (ActivityNotFoundException e) {
            call.reject("No app on this phone can open this file type");
        }
    }

    @PluginMethod
    public void openUrl(PluginCall call) {
        String url = call.getString("url", "");
        if (url == null || !url.matches("(?i)^(https?|tg|mailto|tel):.*")) { call.reject("this link can't be opened"); return; }
        try {
            getContext().startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            call.resolve();
        } catch (ActivityNotFoundException e) { call.reject("No app on this phone can open this link"); }
    }

    // ---- 0.6.0: notifications while the app is closed ---------------------------------------------------------------
    private JSObject notifyState() {
        Context c = getContext();
        PowerManager pm = c.getSystemService(PowerManager.class);
        JSObject r = new JSObject();
        r.put("on", Notifier.enabled(c));
        r.put("scope", Notifier.scope(c));
        r.put("allowed", Notifier.allowed(c));
        r.put("battery", pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName()));
        return r;
    }
    @PluginMethod public void notifyGet(PluginCall call) { call.resolve(notifyState()); }

    /** { on, scope }: switching on asks for Android's permission first. */
    @PluginMethod
    public void notifySet(PluginCall call) {
        boolean on = Boolean.TRUE.equals(call.getBoolean("on", false));
        if (on && Build.VERSION.SDK_INT >= 33 && getPermissionState("notifications") != PermissionState.GRANTED) {
            requestPermissionForAlias("notifications", call, "notifyAsked");
            return;
        }
        notifyApply(call, on);
    }
    @PermissionCallback
    private void notifyAsked(PluginCall call) { notifyApply(call, getPermissionState("notifications") == PermissionState.GRANTED); }
    private void notifyApply(PluginCall call, boolean on) {
        Notifier.save(getContext(), on, call.getString("scope"));
        Notifier.applyOptions();
        KeepAliveService.sync(getContext());
        call.resolve(notifyState());
    }
    /** Android's page for this app's notifications (after a "Don't allow", Android doesn't ask twice). */
    @PluginMethod
    public void notifySettings(PluginCall call) {
        getContext().startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, getContext().getPackageName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        call.resolve();
    }
    /** Ask to be left running when the phone sleeps (else requests can arrive late). */
    @PluginMethod
    public void batteryAsk(PluginCall call) {
        Uri me = Uri.parse("package:" + getContext().getPackageName());
        try { startActivityForResult(call, new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, me), "batteryAsked"); }
        catch (ActivityNotFoundException e) { call.reject("not available on this phone"); }
    }
    @ActivityCallback
    private void batteryAsked(PluginCall call, ActivityResult r) { if (call != null) call.resolve(notifyState()); }

    // ---- 0.6.0: opened from a notification, or something shared from another app -------------------------------------
    private void handleIntent(Intent i) {
        if (i == null || i.getAction() == null) return;
        String a = i.getAction();
        if (a.equals("chat.aircrew.go.OPEN")) {
            JSObject ev = new JSObject();
            ev.put("chatId", i.getLongExtra("chatId", 0));
            ev.put("messageId", i.getLongExtra("messageId", 0));
            notifyListeners("open", ev, true);
        } else if (a.equals(Intent.ACTION_SEND) || a.equals(Intent.ACTION_SEND_MULTIPLE)) {
            List<Uri> uris = new ArrayList<>();
            ClipData clip = i.getClipData();
            if (clip != null) for (int k = 0; k < clip.getItemCount(); k++) if (clip.getItemAt(k).getUri() != null) uris.add(clip.getItemAt(k).getUri());
            CharSequence text = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
            files.execute(() -> {
                JSObject ev = new JSObject();
                ev.put("text", text == null ? "" : text.toString());
                ev.put("files", copyAll(uris));
                notifyListeners("share", ev, true);
            });
        } else return;
        getActivity().setIntent(new Intent());                // handled: a recreated activity must not do it again
    }

    // ---- 0.6.0: picking files natively (any size; the page's file input had to push them through as text) ------------
    /** { kind: 'media' | 'file' | 'camera' } → { files: [{ path, name, mime, size }] } */
    @PluginMethod
    public void pick(PluginCall call) {
        String kind = call.getString("kind", "file");
        Intent i;
        if ("camera".equals(kind)) {
            shot = new File(outgoing(), System.currentTimeMillis() + "_photo.jpg");
            Uri to = FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fileprovider", shot);
            i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, to)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            i.setClipData(ClipData.newRawUri("", to));
        } else if ("media".equals(kind) && Build.VERSION.SDK_INT >= 33) {
            i = new Intent(MediaStore.ACTION_PICK_IMAGES).putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 10);
        } else {
            i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            if ("media".equals(kind)) i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "image/*", "video/*" });
        }
        try { startActivityForResult(call, i, "picked"); }
        catch (ActivityNotFoundException e) { call.reject("No app on this phone can do that"); }
    }
    private static File shot;                                 // where the camera app puts the photo

    @ActivityCallback
    private void picked(PluginCall call, ActivityResult r) {
        if (call == null) return;
        List<Uri> uris = new ArrayList<>();
        Intent d = r.getData();
        boolean ok = r.getResultCode() == Activity.RESULT_OK, camera = "camera".equals(call.getString("kind"));
        if (ok && !camera && d != null) {
            if (d.getClipData() != null) for (int k = 0; k < d.getClipData().getItemCount(); k++) uris.add(d.getClipData().getItemAt(k).getUri());
            else if (d.getData() != null) uris.add(d.getData());
        }
        files.execute(() -> {
            JSArray out = copyAll(uris);
            if (ok && camera && shot != null && shot.length() > 0) out.put(fileInfo(shot, "photo.jpg", "image/jpeg"));
            JSObject res = new JSObject();
            res.put("files", out);
            call.resolve(res);
        });
    }

    private File outgoing() { File d = new File(getContext().getCacheDir(), "outgoing"); d.mkdirs(); return d; }
    private void cleanOutgoing() {
        File[] old = outgoing().listFiles(f -> System.currentTimeMillis() - f.lastModified() > 3 * 24 * 3600_000L);
        if (old != null) for (File f : old) f.delete();
    }
    private static JSObject fileInfo(File f, String name, String mime) {
        JSObject o = new JSObject();
        o.put("path", f.getAbsolutePath()); o.put("name", name); o.put("mime", mime); o.put("size", f.length());
        return o;
    }
    /** TDLib sends from real files: copy what Android hands over into our cache. */
    private JSArray copyAll(List<Uri> uris) {
        JSArray out = new JSArray();
        ContentResolver cr = getContext().getContentResolver();
        for (Uri u : uris) {
            String name = null, mime = cr.getType(u);
            // only what another app shares, never one of our own private files
            if (!"content".equals(u.getScheme()) || (getContext().getPackageName() + ".fileprovider").equals(u.getAuthority())) continue;
            try (Cursor q = cr.query(u, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
                if (q != null && q.moveToFirst()) name = q.getString(0);
            } catch (RuntimeException e) { emit("file: no name: " + e.getClass().getSimpleName()); }
            if (mime == null) mime = "application/octet-stream";
            if (name == null || name.isEmpty()) {
                String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
                name = "file" + (ext == null ? "" : "." + ext);
            }
            File f = new File(outgoing(), System.currentTimeMillis() + "_" + name.replaceAll("[^\\w.\\- ]+", "_"));
            try (InputStream in = cr.openInputStream(u); OutputStream o = new FileOutputStream(f)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while (in != null && (n = in.read(buf)) > 0) o.write(buf, 0, n);
                out.put(fileInfo(f, name, mime));
            } catch (IOException | SecurityException e) { emit("file: couldn't read: " + e.getClass().getSimpleName()); }
        }
        return out;
    }

    // ---- 0.7.0: a phone call with an agent (CallService) ---------------------------------------------------------------
    /** { chatId, name } */
    @PluginMethod
    public void callStart(PluginCall call) {
        if (Build.VERSION.SDK_INT < 29) { call.reject("Calls need Android 10 or newer"); return; }
        if (getPermissionState("mic") != PermissionState.GRANTED) { requestPermissionForAlias("mic", call, "callMicAsked"); return; }
        beginCall(call);
    }
    @PermissionCallback
    private void callMicAsked(PluginCall call) {
        if (getPermissionState("mic") == PermissionState.GRANTED) beginCall(call);
        else call.reject("Allow the microphone for Aircrew Go to call");
    }
    private void beginCall(PluginCall call) {
        long chat = call.getData().optLong("chatId");       // getLong() misses numbers that fit into an int
        if (chat == 0) { call.reject("chatId is required"); return; }
        stopRecorder(true);
        try { CallService.begin(getContext(), chat, call.getString("name", "")); call.resolve(); }
        catch (RuntimeException e) { call.reject("Android refused the call: " + e.getClass().getSimpleName()); }
    }
    /** { what: 'end' | 'mute' | 'unmute' | 'interrupt' | 'resume' | 'route', id } */
    @PluginMethod
    public void callDo(PluginCall call) {
        CallEngine e = CallService.call();
        String what = call.getString("what", "");
        if (e != null) switch (what == null ? "" : what) {
            case "end": e.hangUp(); break;
            case "mute": e.mute(true); break;
            case "unmute": e.mute(false); break;
            case "interrupt": e.interrupt(); break;
            case "resume": CallService.resume(); break;
            case "route": CallService.route(call.getInt("id", 0)); break;
            default: call.reject("unknown: " + what); return;
        }
        call.resolve();
    }
    /** { state } of the running call, or nothing */
    @PluginMethod
    public void callState(PluginCall call) {
        JSObject r = new JSObject();
        JSONObject s = CallService.state();
        if (s != null) r.put("call", s);
        call.resolve(r);
    }
    void call(JSONObject s) { JSObject ev = new JSObject(); ev.put("call", s); notifyListeners("call", ev); }
    void level(float v) { JSObject ev = new JSObject(); ev.put("v", Math.round(v * 100) / 100.0); notifyListeners("callLevel", ev); }

    // ---- 0.6.0: voice messages (Ogg/Opus, what Telegram wants) ------------------------------------------------------
    private MediaRecorder recorder;
    private File voice;
    private long voiceStart;

    @PluginMethod
    public void recordStart(PluginCall call) {
        if (Build.VERSION.SDK_INT < 29) { call.reject("Voice messages need Android 10 or newer"); return; }
        if (getPermissionState("mic") != PermissionState.GRANTED) { requestPermissionForAlias("mic", call, "micAsked"); return; }
        startRecorder(call);
    }
    @PermissionCallback
    private void micAsked(PluginCall call) {
        if (getPermissionState("mic") == PermissionState.GRANTED) startRecorder(call);
        else call.reject("Allow the microphone for Aircrew Go to record");
    }
    private synchronized void startRecorder(PluginCall call) {
        stopRecorder(true);
        voice = new File(outgoing(), System.currentTimeMillis() + "_voice.ogg");
        MediaRecorder r = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(getContext()) : new MediaRecorder();
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC);
            r.setOutputFormat(MediaRecorder.OutputFormat.OGG);
            r.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS);
            r.setAudioSamplingRate(48000);
            r.setAudioEncodingBitRate(32000);
            r.setAudioChannels(1);
            r.setOutputFile(voice.getAbsolutePath());
            r.prepare();
            r.start();
        } catch (IOException | RuntimeException e) { r.release(); call.reject("The microphone isn't available"); return; }
        recorder = r;
        voiceStart = SystemClock.elapsedRealtime();
        call.resolve();
    }
    /** { cancel } → { path, duration } */
    @PluginMethod
    public synchronized void recordStop(PluginCall call) {
        boolean cancel = Boolean.TRUE.equals(call.getBoolean("cancel", false));
        long ms = SystemClock.elapsedRealtime() - voiceStart;
        boolean ok = stopRecorder(cancel);
        JSObject r = new JSObject();
        if (ok && !cancel) { r.put("path", voice.getAbsolutePath()); r.put("duration", Math.max(1, Math.round(ms / 1000f))); }
        call.resolve(r);
    }
    private synchronized boolean stopRecorder(boolean drop) {
        MediaRecorder r = recorder;
        recorder = null;
        if (r == null) return false;
        boolean ok = true;
        try { r.stop(); } catch (RuntimeException e) { ok = false; }      // stopped before anything was recorded
        r.release();
        if ((drop || !ok) && voice != null) voice.delete();
        return ok;
    }
}
