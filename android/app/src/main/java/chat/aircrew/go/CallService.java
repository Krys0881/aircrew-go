package chat.aircrew.go;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import androidx.core.app.NotificationCompat;
import androidx.core.app.Person;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;
import java.security.SecureRandom;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The running call (0.7.0): keeps microphone, sound and Telegram going while the screen is off or another app is in
 * front, with Android's own call notification (and its Hang up). One call at a time.
 */
public class CallService extends Service implements CallEngine.Watcher {
    private static final String HANG_UP = "chat.aircrew.go.HANG_UP";
    private static CallService running;
    private static JSONObject last;                       // the last state, for a page that comes back
    private static String wantedName = "";
    private static long wantedChat;

    private HandlerThread thread;
    private CallEngine call;
    private CallAudio audio;
    private CallLine line;
    private PowerManager.WakeLock awake;

    /** Call this agent. The microphone permission has been given before. */
    static synchronized void begin(Context c, long chat, String name) {
        if (running != null) return;
        wantedChat = chat; wantedName = name;
        ContextCompat.startForegroundService(c, new Intent(c, CallService.class));
    }
    static synchronized CallEngine call() { return running == null ? null : running.call; }
    static synchronized void route(int id) { if (running != null) running.audio.route(id); }
    static synchronized void resume() { if (running != null) running.audio.takeBack(); }
    static synchronized JSONObject state() { return running == null ? null : last; }

    @SuppressLint("WakelockTimeout")                      // released when the call is over
    @Override public void onCreate() {
        super.onCreate();
        Notifier.channels(this);
        try {
            ServiceCompat.startForeground(this, 8, notification(), Build.VERSION.SDK_INT >= 30 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0);
        } catch (RuntimeException e) { TdCore.log("call: Android refused the service: " + e); stopSelf(); return; }
        synchronized (CallService.class) {
            running = this; last = null;
            awake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aircrew-go:call");
            awake.acquire();
            thread = new HandlerThread("call");
            thread.start();
            Handler h = new Handler(thread.getLooper());
            String id = String.format("%06x", new SecureRandom().nextInt(1 << 24));
            line = new CallLine(getApplicationContext(), wantedChat, id);
            audio = new CallAudio(getApplicationContext(), h, v -> { TdJsonPlugin p = TdCore.page(); if (p != null && TdCore.visible) p.level(v); });
            call = new CallEngine(id, wantedChat, wantedName, h, line, audio, this);
            line.connect(call);
        }
        TdCore.start(this, false, null);
        TdCore.log("call: start " + call.id);
        call.start();
    }

    private Notification notification() {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent hang = PendingIntent.getService(this, 0, new Intent(this, CallService.class).setAction(HANG_UP), PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, Notifier.CH_CALL)
            .setSmallIcon(R.drawable.ic_stat_go).setColor(0xFF00B4A4)
            .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(Notifier.person(wantedChat, wantedName), hang))
            .setContentText("On the phone").setCategory(NotificationCompat.CATEGORY_CALL)
            .setUsesChronometer(true).setWhen(System.currentTimeMillis()).setShowWhen(true).setOngoing(true).setSilent(true).build();
    }

    @Override public int onStartCommand(Intent i, int flags, int startId) {
        if (i != null && HANG_UP.equals(i.getAction())) { if (call != null) call.hangUp(); else stopSelf(); }
        return START_NOT_STICKY;
    }

    // ---- the engine's news (on the call's thread) -------------------------------------------------------------------------------
    @Override public void changed(JSONObject s) {
        try { s.put("routes", audio.routes()); } catch (JSONException e) { TdCore.log("call: " + e.getMessage()); }
        synchronized (CallService.class) { last = s; }
        TdJsonPlugin p = TdCore.page();
        if (p != null) p.call(s);
    }
    @Override public void over() { stopSelf(); }

    @Override public void onDestroy() {
        synchronized (CallService.class) { if (running == this) { running = null; last = null; } }
        if (line != null) line.close();
        if (thread != null) thread.quitSafely();
        if (awake != null && awake.isHeld()) awake.release();
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent i) { return null; }
}
