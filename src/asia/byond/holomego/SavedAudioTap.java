package asia.byond.holomego;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The robot's microphone while the maker's speech service holds it (user, 9 Dec 2026: "can we add a prompt
 * that opens the android menu to allow the all file access").
 *
 * When the maker's service (AiuiMixedService) is running, Android can't open the mic array (status -38), and
 * the service only passes on audio after its wake word. But the service has a "save audio" command for any app:
 * the broadcast com.csjbot.aiui.action with start=true makes it write everything it reads from the array, as it
 * reads it, to /sdcard/vtn/cae/alsaRawAudio/MM-dd-hh-mm-ss.pcm (8 channels, 16-bit, 16 kHz, as read from ALSA),
 * plus three more files beside it; start=false closes them. This sends that command while the page listens,
 * reads the raw file as it grows, mixes it like ArrayRecorder, and afterwards stops the saving and deletes the
 * files it made. The service keeps working as before.
 *
 * Reading another app's files on /sdcard needs Android's "All files access" for HoloMe GO, which staff switch on
 * once (the app asks, and the corner menu has a button). The page keeps its microphone open between questions, so
 * while it does, the saving moves to a new file (and the old one is deleted) after a minute, at a moment when nobody
 * is talking, so no question is cut: the switch leaves a gap of about a second. If the app stopped while it was
 * saving, the next start stops it and cleans up.
 */
final class SavedAudioTap {
    static final String ACTION = "com.csjbot.aiui.action";
    static final String ROOT = "/sdcard/vtn/cae/";
    static final String[] DIRS = { "alsaRawAudio", "alsaRecAudio", "caeOutPutAudio", "caeVadAudio" };
    static final int CHANNELS = 8; // the maker's recorder: card AIUI, 8 channels, 16 kHz, 16-bit
    static final long SEGMENT_MS = 60_000;      // after a minute, a new file at the next quiet moment
    static final long QUIET_MS = 1_500;         // nobody talking for this long
    static final long MAX_SEGMENT_MS = 600_000; // and after ten minutes even if it's never quiet (about 190 MB)
    static final long FIND_MS = 3_000;
    static final String PREF = "makerSavingSince";

    interface Failed { void failed(String why); }

    final Context app;
    final SharedPreferences prefs;
    final ArrayRecorder mixer = new ArrayRecorder(CHANNELS);
    volatile boolean running;
    long startedAt;
    long bytesRead;

    SavedAudioTap(Context app) {
        this.app = app;
        prefs = app.getSharedPreferences("holomego", Context.MODE_PRIVATE);
    }

    /** True when the app may read the maker's files: Android's "All files access" (Android 11 and later). */
    static boolean allowed() {
        return Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager();
    }

    /** At start: if the app stopped while the maker was saving for it, stop that and delete the files. */
    void cleanUpAfterCrash() {
        long since = prefs.getLong(PREF, 0);
        if (since == 0) return;
        MicProbe.out("robot microphone: the app stopped while the maker's service was saving audio for it; stopping that now");
        startedAt = since;
        stopSaving();
    }

    synchronized boolean start(final ArrayRecorder.Out out, final Failed failed) {
        if (running) return true;
        if (!allowed()) {
            MicProbe.out("robot microphone: can't read the maker's saved audio: \"All files access\" for HoloMe GO is off");
            return false;
        }
        startedAt = System.currentTimeMillis();
        bytesRead = 0;
        prefs.edit().putLong(PREF, startedAt).apply();
        app.sendBroadcast(new Intent(ACTION).putExtra("start", true));
        running = true;
        new Thread(() -> run(out, failed), "HoloMeGO-saved").start();
        MicProbe.out("robot microphone: asked the maker's speech service to save its microphone audio (" + ACTION + " start)");
        return true;
    }

    synchronized void stop() {
        running = false;
    }

    void run(ArrayRecorder.Out out, Failed failed) {
        try {
            mixer.begin();
            String previous = null;
            while (running) {
                File file = find(previous);
                if (!running) return;
                if (file == null) {
                    MicProbe.out("robot microphone: the maker's service didn't start saving (no new file in " + ROOT + DIRS[0] + " after 3 s)");
                    failed.failed("no saved audio");
                    return;
                }
                if (previous == null) MicProbe.out("robot microphone: reading the maker's saved audio from " + file.getName());
                boolean switching = read(file, out);
                if (!switching) return;
                // The old file is closed and read to its end: delete it, then start a new one. The maker's service names
                // files to the second, so the new one waits for the next second (or it would overwrite the old one).
                delete(file.getName());
                previous = file.getName();
                Thread.sleep(1050 - System.currentTimeMillis() % 1000);
                startedAt = System.currentTimeMillis();
                prefs.edit().putLong(PREF, startedAt).apply();
                app.sendBroadcast(new Intent(ACTION).putExtra("start", true));
            }
        } catch (Throwable e) {
            MicProbe.out("robot microphone: reading the maker's saved audio stopped: " + e);
            failed.failed(String.valueOf(e));
        } finally {
            running = false;
            stopSaving();
        }
    }

    /** Waits up to FIND_MS for the file the maker's service starts after the start command (not the one before). */
    File find(String previous) throws InterruptedException {
        File file = null;
        long until = SystemClock.elapsedRealtime() + FIND_MS;
        while (running && SystemClock.elapsedRealtime() < until) {
            file = newest(new File(ROOT + DIRS[0]));
            if (file != null && !file.getName().equals(previous)) return file;
            Thread.sleep(100);
        }
        return null;
    }

    /**
     * Reads one file as it grows and mixes it to the page. The page keeps its microphone open between questions, so
     * after SEGMENT_MS this waits for a quiet moment (QUIET_MS with nobody talking), then stops the saving and reads
     * what's left: true when it stopped for a new file, false when listening ended.
     */
    boolean read(File file, ArrayRecorder.Out out) throws Exception {
        int frame = CHANNELS * 2;
        byte[] bytes = new byte[ArrayRecorder.RATE / 20 * frame]; // 50 ms
        short[] buf = new short[bytes.length / 2];
        long started = SystemClock.elapsedRealtime();
        long stoppedAt = 0, grewAt = started;
        try (RandomAccessFile r = new RandomAccessFile(file, "r")) {
            long pos = 0;
            while (running) {
                long now = SystemClock.elapsedRealtime();
                if (stoppedAt == 0) {
                    long age = now - started;
                    long quiet = mixer.quietForMs();
                    if (age >= MAX_SEGMENT_MS || (age >= SEGMENT_MS && quiet >= QUIET_MS)) {
                        MicProbe.out("robot microphone: a new file for the maker's saved audio after " + age / 1000 + " s"
                                + (quiet >= QUIET_MS ? ", in a quiet moment" : " (it was never quiet for long)"));
                        app.sendBroadcast(new Intent(ACTION).putExtra("start", false));
                        stoppedAt = now;
                    }
                } else if (now - grewAt > 250 || now - stoppedAt > 1500) {
                    return true; // the old file has stopped growing: everything in it has been read
                }
                long avail = r.length() - pos;
                if (avail < frame * 160) { // under 10 ms waiting
                    Thread.sleep(30);
                    continue;
                }
                grewAt = now;
                if (avail > (long) ArrayRecorder.RATE * frame) {
                    // More than a second behind: skip to the last 200 ms.
                    pos += avail - (long) ArrayRecorder.RATE / 5 * frame;
                    pos -= pos % frame;
                    avail = r.length() - pos;
                }
                int want = (int) Math.min(bytes.length, avail - avail % frame);
                r.seek(pos);
                r.readFully(bytes, 0, want);
                pos += want;
                bytesRead += want;
                ByteBuffer.wrap(bytes, 0, want).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(buf, 0, want / 2);
                mixer.feed(buf, want / 2, out);
            }
        }
        return false;
    }

    /** Deletes one saved set (the same name in each of the maker's four folders). */
    void delete(String name) {
        int count = 0;
        long size = 0;
        for (String d : DIRS) {
            File f = new File(ROOT + d, name);
            long len = f.length();
            if (f.exists() && f.delete()) { count++; size += len; }
        }
        MicProbe.out("robot microphone: deleted the maker's saved audio " + name + " (" + count + " file(s), " + size / 1024 + " KB)");
    }

    /** The newest .pcm in a folder, made since this listen started (the file names only go to the second). */
    File newest(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return null;
        File best = null;
        for (File f : files) {
            if (!f.getName().endsWith(".pcm") || f.lastModified() < startedAt - 2000) continue;
            if (best == null || f.lastModified() > best.lastModified()) best = f;
        }
        return best;
    }

    /** Tells the maker's service to stop saving, then deletes the files it made for this listen. */
    void stopSaving() {
        app.sendBroadcast(new Intent(ACTION).putExtra("start", false));
        final long since = startedAt - 2000;
        new Thread(() -> {
            try { Thread.sleep(500); } catch (InterruptedException ignored) { }
            int count = 0;
            long size = 0;
            for (String d : DIRS) {
                File[] files = new File(ROOT + d).listFiles();
                if (files == null) continue;
                for (File f : files) {
                    if (!f.getName().endsWith(".pcm") || f.lastModified() < since) continue;
                    long len = f.length();
                    if (f.delete()) { count++; size += len; }
                }
            }
            prefs.edit().remove(PREF).apply();
            MicProbe.out("robot microphone: stopped the maker's saving; read " + bytesRead / 1024 + " KB, deleted " + count
                    + " file(s), " + size / 1024 + " KB");
        }, "HoloMeGO-saved-cleanup").start();
    }
}
