package chat.aircrew.go;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;

/**
 * Keeps the Telegram connection while the app is closed, so requests arrive on the phone (0.6.0, only when switched
 * on). Without a running service Android cuts a closed app's network after ~5 s (measured, see 0.5.4).
 */
public class KeepAliveService extends Service {
    /** Start or stop, as the setting says. */
    static void sync(Context c) {
        Intent i = new Intent(c, KeepAliveService.class);
        if (Notifier.enabled(c)) {
            try { ContextCompat.startForegroundService(c, i); }
            catch (RuntimeException e) { TdCore.log("service: Android refused the start: " + e.getClass().getSimpleName()); }
        } else c.stopService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Notifier.channels(this);
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Notification n = new NotificationCompat.Builder(this, Notifier.CH_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_go).setColor(0xFF00B4A4)
            .setContentTitle("Connected").setContentText("You'll hear when an agent needs you")
            .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
            .setPriority(NotificationCompat.PRIORITY_MIN).setOngoing(true).setShowWhen(false).build();
        ServiceCompat.startForeground(this, 7, n, Build.VERSION.SDK_INT >= 34 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : 0);
        if (TdCore.canStartAlone(this)) TdCore.start(this, false, null);
        TdCore.log("service: on");
    }

    @Override public int onStartCommand(Intent i, int flags, int id) { return Notifier.enabled(this) ? START_STICKY : START_NOT_STICKY; }
    @Override public void onDestroy() { TdCore.log("service: off"); super.onDestroy(); }
    @Override public IBinder onBind(Intent i) { return null; }
}
