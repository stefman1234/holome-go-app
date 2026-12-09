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
 * while it does, the saving starts again in a new file every minute and the old files are deleted (about 20 MB at
 * most). If the app stopped while it was saving, the next start stops it and cleans up.
 */
final class SavedAudioTap {
    static final String ACTION = "com.csjbot.aiui.action";
    static final String ROOT = "/sdcard/vtn/cae/";
    static final String[] DIRS = { "alsaRawAudio", "alsaRecAudio", "caeOutPutAudio", "caeVadAudio" };
    static final int CHANNELS = 8; // the maker's recorder: card AIUI, 8 channels, 16 kHz, 16-bit
    static final long SEGMENT_MS = 60_000; // a new file every minute; about 20 MB on the robot at most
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
            boolean first = true;
            while (running) {
                File file = find();
                if (!running) return;
                if (file == null) {
                    MicProbe.out("robot microphone: the maker's service didn't start saving (no new file in " + ROOT + DIRS[0] + " after 3 s)");
                    failed.failed("no saved audio");
                    return;
                }
                if (first) MicProbe.out("robot microphone: reading the maker's saved audio from " + file.getName());
                first = false;
                read(file, out);
                if (!running) return;
                // The page keeps its microphone open between questions, so the saving can run for a long time:
                // every SEGMENT_MS it starts again in a new file and the old ones are deleted.
                stopSaving();
                Thread.sleep(700);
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

    /** Waits up to FIND_MS for the file the maker's service starts after the start command. */
    File find() throws InterruptedException {
        File file = null;
        long until = SystemClock.elapsedRealtime() + FIND_MS;
        while (running && file == null && SystemClock.elapsedRealtime() < until) {
            file = newest(new File(ROOT + DIRS[0]));
            if (file == null) Thread.sleep(100);
        }
        return file;
    }

    /** Reads one file as it grows, for up to SEGMENT_MS, and mixes it to the page. */
    void read(File file, ArrayRecorder.Out out) throws Exception {
        int frame = CHANNELS * 2;
        byte[] bytes = new byte[ArrayRecorder.RATE / 20 * frame]; // 50 ms
        short[] buf = new short[bytes.length / 2];
        long started = SystemClock.elapsedRealtime();
        try (RandomAccessFile r = new RandomAccessFile(file, "r")) {
            long pos = 0;
            while (running && SystemClock.elapsedRealtime() - started < SEGMENT_MS) {
                long avail = r.length() - pos;
                if (avail < frame * 160) { // under 10 ms waiting
                    Thread.sleep(30);
                    continue;
                }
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
