package chat.aircrew.go;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.Handler;
import android.os.PowerManager;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Microphone, loudspeaker and the way the sound takes during a call (0.7.0). Uses Android's call mode, so the phone
 * removes the agent's own voice from what the microphone hears, and headsets and the car work like in any other call.
 */
final class CallAudio implements CallEngine.Audio {
    interface Source { int read(short[] frame) throws IOException; void close(); }
    interface Level { void now(float v); }

    private static final AudioAttributes VOICE = new AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
    private static final List<Integer> WORN = Arrays.asList(26 /* BLE_HEADSET */, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 23 /* HEARING_AID */,
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES);

    private final Context c;
    private final Handler h;
    private final AudioManager am;
    private final Level level;
    private CallEngine call;
    private volatile boolean open;
    private MediaPlayer player;
    private Runnable done;
    private boolean paused;
    private AudioFocusRequest focus;
    private PowerManager.WakeLock dark;             // screen off at the ear
    private int route;                              // the device in use (AudioDeviceInfo id), 0 = Android decides
    private boolean headset, chosen;                // chosen = he picked it himself
    private volatile boolean bluetooth, moved;      // moved = another microphone since the last look

    CallAudio(Context c, Handler h, Level level) { this.c = c; this.h = h; this.level = level; am = c.getSystemService(AudioManager.class); }

    // ---- begin and end --------------------------------------------------------------------------------------------------------
    @Override public void open(CallEngine e) {
        call = e; open = true;
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(VOICE)
            .setOnAudioFocusChangeListener(f -> {                     // a phone call comes in, or is over
                TdCore.log("call: sound focus " + f);
                if (f == AudioManager.AUDIOFOCUS_GAIN) call.hold(false);
                else if (f == AudioManager.AUDIOFOCUS_LOSS || f == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) call.hold(true);
            }, h).build();
        if (am.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { call.fail("Another call is using the phone."); return; }
        am.setMode(AudioManager.MODE_IN_COMMUNICATION);
        am.registerAudioDeviceCallback(devices, h);                   // tells the present devices at once
        pickRoute();
        new Thread(this::listen, "call-mic").start();
    }
    @Override public void close() {
        open = false;
        stop();
        am.unregisterAudioDeviceCallback(devices);
        dark(false);
        if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice(); else am.setSpeakerphoneOn(false);
        am.setMode(AudioManager.MODE_NORMAL);
        if (focus != null) am.abandonAudioFocusRequest(focus);
    }
    /** After another app took the sound for good: he taps to go on. */
    void takeBack() { h.post(() -> { if (open && am.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { am.setMode(AudioManager.MODE_IN_COMMUNICATION); call.hold(false); } }); }

    // ---- the microphone ---------------------------------------------------------------------------------------------------------
    private void listen() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        try (SpeechDetector voice = new SpeechDetector(c)) {
            SpeechGate gate = new SpeechGate(call);
            short[] f = new short[SpeechDetector.FRAME];
            Source mic = source();
            int bad = 0, n = 0;
            float loud = -90;
            try {
                while (open) {
                    if (mic.read(f) < f.length) {
                        if (++bad > 20) throw new IOException("the microphone went silent");
                        if (bad % 5 == 0) { mic.close(); mic = source(); }
                        continue;
                    }
                    bad = 0;
                    int guard = call.guard();
                    if (moved) { moved = false; gate.otherMicrophone(); }
                    if (guard == SpeechGate.CLOSED) gate.reset(); else gate.frame(f, voice.voice(f), guard);
                    loud = Math.max(loud, SpeechGate.loudness(f));
                    if (++n % 4 == 0) { level.now(guard == SpeechGate.CLOSED ? 0 : Math.max(0, Math.min(1, (loud + 55) / 40))); loud = -90; }
                }
            } finally { mic.close(); }
        } catch (Exception | LinkageError e) {
            TdCore.log("call: microphone: " + e);
            if (open) call.fail("The microphone isn't available.");
        }
    }
    /** tests only: a microphone that hears what the test wants */
    static volatile Source pretend;
    private Source source() throws IOException { return pretend != null ? pretend : new Mic(); }

    private static final class Mic implements Source {
        private final AudioRecord r;
        private AcousticEchoCanceler echo;
        private NoiseSuppressor noise;
        @SuppressLint("MissingPermission")          // asked for before the call starts
        Mic() throws IOException {
            int min = AudioRecord.getMinBufferSize(SpeechDetector.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            try {
                r = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, SpeechDetector.RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(min, SpeechDetector.FRAME * 2 * 8));
            } catch (IllegalArgumentException | SecurityException e) { throw new IOException(e); }
            if (r.getState() != AudioRecord.STATE_INITIALIZED) { r.release(); throw new IOException("not ready"); }
            if (AcousticEchoCanceler.isAvailable() && (echo = AcousticEchoCanceler.create(r.getAudioSessionId())) != null) echo.setEnabled(true);
            if (NoiseSuppressor.isAvailable() && (noise = NoiseSuppressor.create(r.getAudioSessionId())) != null) noise.setEnabled(true);
            TdCore.log("call: microphone on, echo removal " + (echo != null && echo.getEnabled() ? "on" : "not offered"));
            r.startRecording();
        }
        @Override public int read(short[] f) {
            int got = 0;
            while (got < f.length) { int n = r.read(f, got, f.length - got); if (n <= 0) return got; got += n; }
            return got;
        }
        @Override public void close() {
            if (echo != null) echo.release();
            if (noise != null) noise.release();
            try { r.stop(); } catch (IllegalStateException ignored) { /* was not recording */ }
            r.release();
        }
    }

    // ---- the agent's voice --------------------------------------------------------------------------------------------------------
    @Override public void play(File f, Runnable then) {
        stop();
        MediaPlayer p = new MediaPlayer();
        player = p; done = then; paused = false;
        try {
            p.setAudioAttributes(VOICE);
            p.setDataSource(f.getAbsolutePath());
            p.setOnCompletionListener(x -> finished(p));
            p.setOnErrorListener((x, a, b) -> { TdCore.log("call: can't play: " + a + "/" + b); finished(p); return true; });
            p.prepare();
            p.start();
        } catch (IOException | IllegalStateException e) { TdCore.log("call: can't play: " + e.getClass().getSimpleName()); h.post(() -> finished(p)); }
    }
    private void finished(MediaPlayer p) {
        if (player != p) return;
        Runnable r = done;
        stop();
        if (r != null) r.run();
    }
    @Override public void pause() { if (player != null && !paused) { paused = true; try { player.pause(); } catch (IllegalStateException ignored) { /* just ended */ } } }
    @Override public void resume() {
        if (player == null || !paused) return;
        paused = false;
        try { player.seekTo(Math.max(0, player.getCurrentPosition() - 400)); player.start(); } catch (IllegalStateException ignored) { /* just ended */ }
    }
    @Override public void stop() {
        MediaPlayer p = player;
        player = null; done = null; paused = false;
        if (p != null) p.release();
    }

    // ---- small sounds, so that he knows without looking ------------------------------------------------------------------------------
    @Override public void tone(CallEngine.Tone t) {
        double[][] notes;                           // { pitch, seconds, volume }
        switch (t) {
            case RING: notes = new double[][] { { 440, .35, .10 }, { 0, .12, 0 }, { 440, .35, .10 } }; break;
            case WAIT: notes = new double[][] { { 660, .05, .05 }, { 0, .09, 0 }, { 660, .05, .05 } }; break;
            case ERROR: notes = new double[][] { { 330, .16, .14 }, { 0, .05, 0 }, { 262, .24, .14 } }; break;
            default: notes = new double[][] { { 587, .12, .12 }, { 0, .03, 0 }, { 392, .22, .12 } };
        }
        final int rate = 16000;
        int len = 0, at = 0;
        for (double[] n : notes) len += (int) (n[1] * rate);
        short[] pcm = new short[len];
        for (double[] n : notes) {
            int m = (int) (n[1] * rate);
            for (int i = 0; i < m; i++) {
                double soft = Math.min(1, Math.min(i, m - i) / (rate * .012));
                pcm[at++] = (short) (32767 * n[2] * soft * Math.sin(2 * Math.PI * n[0] * i / rate));
            }
        }
        try {
            AudioTrack a = new AudioTrack.Builder().setAudioAttributes(VOICE).setTransferMode(AudioTrack.MODE_STATIC)
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(len * 2).build();
            a.write(pcm, 0, len);
            a.play();
            h.postDelayed(a::release, len * 1000L / rate + 400);
        } catch (RuntimeException e) { TdCore.log("call: no tone: " + e.getClass().getSimpleName()); }
    }

    // ---- where the sound goes ----------------------------------------------------------------------------------------------------------
    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] d) { changed(d); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] d) { changed(d); }
        private void changed(AudioDeviceInfo[] d) {
            boolean worn = false;
            for (AudioDeviceInfo i : d) { worn |= WORN.contains(i.getType()); if (i.getId() == route) chosen = false; }
            if (!worn || !open) return;
            chosen = false;                         // a headset came or went: go with it
            pickRoute();
            call.refresh();
        }
    };
    private List<AudioDeviceInfo> available() {
        if (Build.VERSION.SDK_INT >= 31) return am.getAvailableCommunicationDevices();
        return new ArrayList<>();
    }
    /** A headset or the car when there is one, else the loudspeaker. A watch only when he picks it. */
    private void pickRoute() {
        if (chosen) return;
        AudioDeviceInfo best = null;
        for (AudioDeviceInfo d : available()) {
            int w = WORN.indexOf(d.getType());
            boolean speaker = d.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
            if ((w < 0 && !speaker) || watch(d)) continue;
            if (best == null || rank(d) < rank(best)) best = d;
        }
        use(best);
    }
    private static int rank(AudioDeviceInfo d) { int w = WORN.indexOf(d.getType()); return w < 0 ? 99 : w; }
    private static boolean watch(AudioDeviceInfo d) { return String.valueOf(d.getProductName()).matches("(?i).*(watch|fit\\s?\\d|\\bband\\b|\\bring\\b).*"); }

    private void use(AudioDeviceInfo d) {
        if (Build.VERSION.SDK_INT < 31) { headset = false; am.setSpeakerphoneOn(route != 1); return; }
        if (d == null) { route = 0; headset = bluetooth = false; return; }
        if (!am.setCommunicationDevice(d)) TdCore.log("call: Android refused the sound route " + d.getType());
        if (route != d.getId()) moved = true;
        route = d.getId();
        headset = WORN.contains(d.getType());
        bluetooth = kind(d).equals("bluetooth");
        dark(d.getType() == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE);
        TdCore.log("call: sound through " + kind(d));
    }
    @Override public boolean headset() { return headset; }
    @Override public boolean bluetooth() { return bluetooth; }

    void route(int id) {
        h.post(() -> {
            if (!open) return;
            chosen = true;
            if (Build.VERSION.SDK_INT < 31) { route = id; use(null); }
            else for (AudioDeviceInfo d : available()) if (d.getId() == id) use(d);
            call.refresh();
        });
    }
    private static String kind(AudioDeviceInfo d) {
        switch (d.getType()) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "speaker";
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "ear";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: case 26: return "bluetooth";
            default: return WORN.contains(d.getType()) ? "headset" : "other";
        }
    }
    /** [{ id, kind, name, on }], for the call screen */
    JSONArray routes() throws JSONException {
        JSONArray out = new JSONArray();
        if (Build.VERSION.SDK_INT < 31) {
            for (int i = 0; i < 2; i++) out.put(new JSONObject().put("id", i).put("kind", i == 0 ? "speaker" : "ear").put("name", "").put("on", route == i));
            return out;
        }
        for (AudioDeviceInfo d : available()) {
            String k = kind(d);
            if (k.equals("other")) continue;
            String name = k.equals("bluetooth") || k.equals("headset") ? String.valueOf(d.getProductName()) : "";
            out.put(new JSONObject().put("id", d.getId()).put("kind", k).put("name", name.equals(Build.MODEL) ? "" : name).put("on", d.getId() == route));
        }
        return out;
    }
    @SuppressLint("WakelockTimeout")
    private void dark(boolean on) {
        if (dark == null) {
            if (!on) return;
            PowerManager pm = c.getSystemService(PowerManager.class);
            if (!pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return;
            dark = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "aircrew-go:ear");
        }
        if (on && !dark.isHeld()) dark.acquire(); else if (!on && dark.isHeld()) dark.release();
    }
}
