package asia.byond.holomego;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The robot's microphone array for tap-to-talk (user, 8 Dec 2026: "Yes, full version").
 *
 * On the robot Android refuses every recording (AudioFlinger status -38), the WebView's included. The
 * robot maker's speech service (AiuiMixedService) reads the mic array itself and can hand its cleaned
 * 16 kHz audio to another app: we call its bindAslaServer(package, service), it binds to MicTapService
 * and sends every block through sendAlsaData(byte[]).
 *
 * This stays connected while the app runs, to every running copy of that service, and keeps a log of
 * what arrives: every 10 seconds while audio comes in (bytes and levels per copy), once a minute while
 * nothing does. While the page listens (robot-mic.js on omar asks through the HoloMeGORobotMic bridge),
 * the audio of one copy goes to the page, which hands it to the conversation as its microphone.
 *
 * It never starts the maker's service (it only connects to a copy that is already running); copies that
 * aren't running are tried again every minute. No audio is stored; only levels are logged.
 */
final class RobotMic implements MicTapService.Listener {
    static final String CONNECTER = MicProbe.CONNECTER;
    static final int TRANSACTION_BIND = 1;
    static final long REPORT_MS = 10_000;
    static final long QUIET_REPORT_MS = 60_000;
    static final long RETRY_MS = 60_000;

    interface Sink { void onPcm(byte[] pcm); }

    static RobotMic instance;

    final Context app;
    final Handler worker;
    final List<ComponentName> targets;
    final Map<ComponentName, ServiceConnection> connected = new LinkedHashMap<>();
    final Map<Integer, Stats> bySource = new LinkedHashMap<>();
    volatile boolean available;
    volatile Sink sink;
    volatile int chosenUid = -1;
    long lastQuietReport;
    long forwardedBytes;
    boolean everHeard;

    static final class Stats {
        final String name;
        long bytes, chunks, samples, totalBytes;
        double sum;
        int peak;
        Stats(String name) { this.name = name; }
    }

    /** Called by MicProbe once it knows where the maker's service is installed. */
    static synchronized void start(Context context, Handler worker, List<ComponentName> targets) {
        if (instance != null) return;
        instance = new RobotMic(context.getApplicationContext(), worker, targets);
        MicTapService.listener = instance;
        worker.post(instance::connectAll);
        worker.postDelayed(instance::report, REPORT_MS);
    }

    private RobotMic(Context app, Handler worker, List<ComponentName> targets) {
        this.app = app;
        this.worker = worker;
        this.targets = new ArrayList<>(targets);
        lastQuietReport = SystemClock.elapsedRealtime();
    }

    // ---------- connecting ----------

    void connectAll() {
        int before = connected.size();
        for (ComponentName t : targets) {
            if (connected.containsKey(t)) continue;
            try {
                connectOne(t);
            } catch (Throwable e) {
                MicProbe.out("maker's speech service " + t.flattenToShortString() + ": " + e);
            }
        }
        available = !connected.isEmpty();
        if (connected.size() < targets.size()) worker.postDelayed(this::connectAll, RETRY_MS);
        if (connected.size() != before || before == 0) {
            MicProbe.out("robot microphone: connected to " + connected.size() + " of " + targets.size()
                    + " copies of the maker's speech service" + (connected.size() < targets.size() ? " (the rest are tried again every minute)" : ""));
        }
    }

    void connectOne(final ComponentName target) throws Exception {
        final Object lock = new Object();
        final IBinder[] got = new IBinder[1];
        ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                synchronized (lock) { got[0] = service; lock.notifyAll(); }
                if (connected.containsKey(name)) {
                    // The maker's service restarted: ask it again for its audio.
                    worker.post(() -> askForAudio(name, service));
                }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                MicProbe.out("maker's speech service " + name.flattenToShortString() + " went away (it may come back)");
            }
        };
        // Flags 0: only connect to a copy that is already running; never start the maker's service.
        if (!app.bindService(new Intent().setComponent(target), conn, 0)) {
            MicProbe.unbind(app, conn);
            return;
        }
        IBinder binder;
        synchronized (lock) {
            long until = SystemClock.elapsedRealtime() + 5000;
            while (got[0] == null && SystemClock.elapsedRealtime() < until) lock.wait(500);
            binder = got[0];
        }
        if (binder == null) {
            MicProbe.unbind(app, conn);
            return;
        }
        String descriptor = binder.getInterfaceDescriptor();
        if (!CONNECTER.equals(descriptor)) {
            MicProbe.out("maker's speech service " + target.flattenToShortString() + " answers as " + descriptor + ", not " + CONNECTER);
            MicProbe.unbind(app, conn);
            return;
        }
        if (askForAudio(target, binder)) connected.put(target, conn);
        else MicProbe.unbind(app, conn);
    }

    boolean askForAudio(ComponentName target, IBinder binder) {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CONNECTER);
            data.writeString(app.getPackageName());
            data.writeString(MicTapService.class.getName());
            binder.transact(TRANSACTION_BIND, data, reply, 0);
            reply.readException();
            MicProbe.out("asked " + target.getPackageName() + "'s speech service to send its audio to HoloMe GO");
            return true;
        } catch (Exception e) {
            MicProbe.out("bindAslaServer on " + target.flattenToShortString() + " failed: " + e);
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    // ---------- audio ----------

    @Override
    public void onAudio(int uid, byte[] b) {
        if (b == null || b.length == 0) return;
        synchronized (this) {
            Stats s = bySource.get(uid);
            if (s == null) {
                String[] names = app.getPackageManager().getPackagesForUid(uid);
                s = new Stats(names == null || names.length == 0 ? "uid " + uid : String.join(",", names));
                bySource.put(uid, s);
            }
            s.bytes += b.length;
            s.totalBytes += b.length;
            s.chunks++;
            for (int i = 0; i + 1 < b.length; i += 2) {
                int v = (short) ((b[i] & 0xff) | (b[i + 1] << 8));
                s.sum += (double) v * v;
                s.peak = Math.max(s.peak, Math.abs(v));
                s.samples++;
            }
            if (chosenUid == -1) chosenUid = uid;
        }
        Sink to = sink;
        if (to != null && uid == chosenUid) {
            forwardedBytes += b.length;
            to.onPcm(b);
        }
    }

    void report() {
        long now = SystemClock.elapsedRealtime();
        StringBuilder line = new StringBuilder();
        synchronized (this) {
            for (Stats s : bySource.values()) {
                if (s.bytes == 0) continue;
                line.append(String.format(Locale.US, "\n    %s: %d bytes in %d blocks (%.0f bytes/s), level %s",
                        s.name, s.bytes, s.chunks, s.bytes * 1000.0 / REPORT_MS,
                        s.samples == 0 ? "?" : MicProbe.level(Math.sqrt(s.sum / s.samples), s.peak)));
                s.bytes = s.chunks = s.samples = 0;
                s.sum = 0;
                s.peak = 0;
            }
        }
        if (line.length() > 0) {
            if (!everHeard) {
                everHeard = true;
                MicProbe.out("AUDIO FROM THE ROBOT'S MICROPHONE IS ARRIVING through the maker's speech service");
            }
            MicProbe.out("robot microphone, last 10 s" + (sink != null ? " (the page is listening)" : "") + ":" + line);
            lastQuietReport = now;
        } else if (now - lastQuietReport >= QUIET_REPORT_MS) {
            MicProbe.out("robot microphone: no audio from the maker's speech service in the last minute (connected to "
                    + connected.size() + " of " + targets.size() + " copies" + (sink != null ? "; the page is listening" : "") + ")");
            lastQuietReport = now;
        }
        worker.postDelayed(this::report, REPORT_MS);
    }

    // ---------- the page ----------

    void listen(Sink to, String why) {
        sink = to;
        forwardedBytes = 0;
        MicProbe.out("robot microphone: the page started listening (" + why + "); connected to " + connected.size()
                + " copies, audio " + (everHeard ? "has arrived before" : "hasn't arrived yet"));
    }

    void stopListening(String why) {
        if (sink == null) return;
        sink = null;
        MicProbe.out("robot microphone: the page stopped listening (" + why + "); " + forwardedBytes + " bytes went to it");
    }

    String status() {
        return "{\"available\":" + available + ",\"connected\":" + connected.size() + ",\"heard\":" + everHeard
                + ",\"listening\":" + (sink != null) + "}";
    }
}
