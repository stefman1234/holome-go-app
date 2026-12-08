package asia.byond.holomego;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.media.MicrophoneInfo;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Finds out where the microphone is on this device and whether HoloMe GO can get to it (user, 8 Dec
 * 2026). On the robot every tap-to-talk failed: Android allowed the microphone, then AudioFlinger
 * couldn't open a recording (status -38).
 *
 * Runs once, in the background, a few seconds after each start; every line goes to the diagnostics log
 * as [mic]. It reads what Android and the system expose (audio inputs, USB devices, sound cards, audio
 * properties, the maker's installed apps and their services), tries ordinary recordings from each audio
 * source and each input device (levels only), and, if the maker's speech service (AiuiMixedService) is
 * running, asks it for its audio for a few seconds (MicTapService) and logs the levels. It never starts
 * the maker's service, and no audio is kept or sent anywhere.
 */
final class MicProbe {
    static final String VENDOR_SERVICE = "com.csjbot.asragent.aiui_soft.AiuiMixedService";
    static final String CONNECTER = "com.csjbot.asragent.IAlsaServerConnecter";
    static final int TRANSACTION_BIND = 1;
    static final long TAP_SECONDS = 3;
    static final int RECORD_MS = 700;
    static final Pattern VENDOR_PACKAGE = Pattern.compile(
            "(?i).*(csj|aiui|iflytek|shimeta|robot|speech|asr|voice|vtn|slamtec|robohub|mic|audio|cae).*");
    static final Pattern VENDOR_CLASS = Pattern.compile(
            "(?i).*(aiui|alsa|asragent|iflytek|\\.cae|speech|asr|voice|wakeup|record|microphone).*");

    static Handler worker;
    static boolean recordingSkipped;
    static final List<ComponentName> vendorServices = new ArrayList<>();

    static void out(String line) {
        Log.i(Diag.TAG, "[mic] " + line);
        if (Diag.instance != null) Diag.instance.add("mic", line);
    }

    static synchronized Handler worker() {
        if (worker == null) {
            HandlerThread t = new HandlerThread("HoloMeGO-mic");
            t.start();
            worker = new Handler(t.getLooper());
        }
        return worker;
    }

    /** The whole check, once per start of the app. */
    static void start(final Context context, long delayMs) {
        final Context app = context.getApplicationContext();
        worker().postDelayed(() -> run(app), delayMs);
    }

    /** Microphone permission just arrived: do the recording part that had to be skipped. */
    static void permissionGranted(final Context context) {
        if (!recordingSkipped) return;
        recordingSkipped = false;
        final Context app = context.getApplicationContext();
        worker().post(() -> {
            out("microphone permission now allowed; trying the recordings that were skipped");
            step("recordings", () -> recordings(app));
        });
    }

    interface Step { void run() throws Exception; }

    static void step(String name, Step s) {
        try {
            s.run();
        } catch (Throwable e) {
            out(name + " failed: " + e);
        }
    }

    static void run(final Context app) {
        out("---- microphone check: where is the microphone and can HoloMe GO get to it? ----");
        step("permission", () -> out("microphone permission (RECORD_AUDIO): "
                + (hasMic(app) ? "allowed" : "NOT allowed yet")));
        step("audio manager", () -> audioManager(app));
        step("usb", () -> usb(app));
        step("sound cards", MicProbe::soundCards);
        step("properties", MicProbe::properties);
        step("packages", () -> packages(app));
        step("recordings", () -> recordings(app));
        step("maker's speech service", () -> vendorTap(app));
    }

    static boolean hasMic(Context app) {
        return app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    // ---------- what Android's audio system says ----------

    static void audioManager(Context app) {
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        out("audio mode " + am.getMode() + ", microphone muted " + am.isMicrophoneMute()
                + ", unprocessed source supported " + am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)
                + ", output rate " + am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE));
        AudioDeviceInfo[] inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
        out("Android lists " + inputs.length + " audio input(s)" + (inputs.length == 0 ? " -- NO MICROPHONE AT ALL as far as Android knows" : ":"));
        for (AudioDeviceInfo d : inputs) out("  input " + describe(d));
        AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        out("Android lists " + outputs.length + " audio output(s):");
        for (AudioDeviceInfo d : outputs) out("  output " + describe(d));
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                List<MicrophoneInfo> mics = am.getMicrophones();
                out("Android's microphone descriptions: " + mics.size());
                for (MicrophoneInfo m : mics) {
                    out("  microphone \"" + m.getDescription() + "\" type " + typeName(m.getType()) + " address " + m.getAddress()
                            + " location " + m.getLocation() + " group " + m.getGroup() + " index " + m.getIndexInTheGroup());
                }
            } catch (Exception e) {
                out("microphone descriptions unavailable: " + e);
            }
        }
        List<AudioRecordingConfiguration> active = am.getActiveRecordingConfigurations();
        out("recordings running right now (any app): " + active.size());
        for (AudioRecordingConfiguration c : active) {
            AudioDeviceInfo d = Build.VERSION.SDK_INT >= 29 ? c.getAudioDevice() : null;
            out("  source " + sourceName(c.getClientAudioSource()) + ", format " + c.getFormat()
                    + ", device " + (d == null ? "?" : describe(d)));
        }
    }

    static String describe(AudioDeviceInfo d) {
        StringBuilder s = new StringBuilder();
        s.append('#').append(d.getId()).append(' ').append(typeName(d.getType()))
                .append(" \"").append(d.getProductName()).append('"');
        if (Build.VERSION.SDK_INT >= 28) s.append(" address \"").append(d.getAddress()).append('"');
        s.append(" channels ").append(Arrays.toString(d.getChannelCounts()))
                .append(" rates ").append(Arrays.toString(d.getSampleRates()))
                .append(" encodings ").append(Arrays.toString(d.getEncodings()));
        return s.toString();
    }

    static String typeName(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: return "BUILTIN_MIC";
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "BUILTIN_SPEAKER";
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "BUILTIN_EARPIECE";
            case AudioDeviceInfo.TYPE_USB_DEVICE: return "USB_DEVICE";
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "USB_HEADSET";
            case AudioDeviceInfo.TYPE_USB_ACCESSORY: return "USB_ACCESSORY";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "WIRED_HEADSET";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return "WIRED_HEADPHONES";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "BLUETOOTH_SCO";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "BLUETOOTH_A2DP";
            case AudioDeviceInfo.TYPE_LINE_ANALOG: return "LINE_ANALOG";
            case AudioDeviceInfo.TYPE_LINE_DIGITAL: return "LINE_DIGITAL";
            case AudioDeviceInfo.TYPE_HDMI: return "HDMI";
            case AudioDeviceInfo.TYPE_TELEPHONY: return "TELEPHONY";
            case AudioDeviceInfo.TYPE_FM_TUNER: return "FM_TUNER";
            case AudioDeviceInfo.TYPE_TV_TUNER: return "TV_TUNER";
            case AudioDeviceInfo.TYPE_REMOTE_SUBMIX: return "REMOTE_SUBMIX";
            case AudioDeviceInfo.TYPE_BUS: return "BUS";
            case AudioDeviceInfo.TYPE_IP: return "IP";
            case AudioDeviceInfo.TYPE_AUX_LINE: return "AUX_LINE";
            case AudioDeviceInfo.TYPE_BLE_HEADSET: return "BLE_HEADSET";
            default: return "type " + type;
        }
    }

    static String sourceName(int source) {
        switch (source) {
            case MediaRecorder.AudioSource.DEFAULT: return "DEFAULT";
            case MediaRecorder.AudioSource.MIC: return "MIC";
            case MediaRecorder.AudioSource.CAMCORDER: return "CAMCORDER";
            case MediaRecorder.AudioSource.VOICE_RECOGNITION: return "VOICE_RECOGNITION";
            case MediaRecorder.AudioSource.VOICE_COMMUNICATION: return "VOICE_COMMUNICATION";
            case MediaRecorder.AudioSource.UNPROCESSED: return "UNPROCESSED";
            case MediaRecorder.AudioSource.VOICE_PERFORMANCE: return "VOICE_PERFORMANCE";
            default: return "source " + source;
        }
    }

    // ---------- USB, sound cards, properties ----------

    static void usb(Context app) {
        UsbManager um = (UsbManager) app.getSystemService(Context.USB_SERVICE);
        if (um == null) { out("no USB host service"); return; }
        java.util.Map<String, UsbDevice> all = um.getDeviceList();
        out("USB devices: " + all.size());
        for (UsbDevice d : all.values()) {
            StringBuilder s = new StringBuilder("  usb ").append(d.getDeviceName())
                    .append(String.format(Locale.US, " vendor %04x product %04x class %d", d.getVendorId(), d.getProductId(), d.getDeviceClass()));
            try {
                s.append(" \"").append(d.getManufacturerName()).append(" / ").append(d.getProductName()).append('"');
            } catch (SecurityException e) {
                s.append(" (name needs USB permission)");
            }
            s.append(" interfaces");
            for (int i = 0; i < d.getInterfaceCount(); i++) {
                UsbInterface f = d.getInterface(i);
                s.append(' ').append(f.getId()).append(':').append(usbClass(f.getInterfaceClass()))
                        .append('/').append(f.getInterfaceSubclass()).append(" (").append(f.getEndpointCount()).append(" endpoints)");
            }
            out(s.toString());
        }
    }

    static String usbClass(int c) {
        switch (c) {
            case 1: return "AUDIO";
            case 2: return "COMM";
            case 3: return "HID";
            case 8: return "STORAGE";
            case 9: return "HUB";
            case 10: return "CDC";
            case 14: return "VIDEO";
            case 255: return "VENDOR";
            default: return String.valueOf(c);
        }
    }

    static void soundCards() {
        for (String path : new String[] { "/proc/asound/cards", "/proc/asound/pcm", "/proc/asound/devices" }) {
            File f = new File(path);
            try {
                String text = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
                out(path + ":\n" + text);
            } catch (Exception e) {
                out(path + ": can't read (" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")");
            }
        }
        String[] snd = new File("/dev/snd").list();
        out("/dev/snd: " + (snd == null ? "can't list" : Arrays.toString(snd)));
        for (String path : new String[] { "/sdcard/vtn", "/sdcard/vtn/cae", "/sdcard/.csj" }) {
            out(path + " exists: " + new File(path).exists());
        }
    }

    static void properties() throws Exception {
        java.lang.Process p = new ProcessBuilder("getprop").redirectErrorStream(true).start();
        Pattern keep = Pattern.compile("(?i).*(audio|alsa|mic|aiui|usb\\.(config|state)|csj|shimeta|record|vendor\\.media|ro\\.board|ro\\.product\\.(model|device|board)|ro\\.build\\.(display|version\\.(release|sdk))).*");
        StringBuilder s = new StringBuilder();
        int n = 0;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                if (keep.matcher(line).matches()) { s.append('\n').append(line); n++; }
            }
        }
        p.waitFor();
        out("audio-related system properties (" + n + "):" + s);
    }

    // ---------- the maker's apps ----------

    static void packages(Context app) {
        PackageManager pm = app.getPackageManager();
        List<PackageInfo> all = pm.getInstalledPackages(0);
        out("installed packages: " + all.size() + " (if this is small, Android is hiding the others from the app)");
        StringBuilder names = new StringBuilder();
        for (PackageInfo p : all) {
            boolean system = p.applicationInfo != null && (p.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            boolean vendorish = VENDOR_PACKAGE.matcher(p.packageName).matches();
            List<String> hits = new ArrayList<>();
            try {
                PackageInfo withServices = pm.getPackageInfo(p.packageName, PackageManager.GET_SERVICES | PackageManager.MATCH_DISABLED_COMPONENTS);
                if (withServices.services != null) {
                    for (ServiceInfo s : withServices.services) {
                        if (VENDOR_SERVICE.equals(s.name)) {
                            synchronized (vendorServices) { vendorServices.add(new ComponentName(s.packageName, s.name)); }
                        }
                        if (vendorish || VENDOR_CLASS.matcher(s.name).matches()) {
                            hits.add(s.name + (s.exported ? " exported" : " private") + (s.enabled ? "" : " DISABLED")
                                    + (s.permission == null ? "" : " needs " + s.permission));
                        }
                    }
                }
            } catch (Exception e) {
                hits.add("(services unreadable: " + e + ")");
            }
            if (!vendorish && hits.isEmpty()) continue;
            names.append("\n  ").append(p.packageName).append(' ').append(p.versionName).append(system ? " [system]" : "");
            for (String h : hits) names.append("\n      service ").append(h);
        }
        out("the maker's apps and any speech/microphone services:" + (names.length() == 0 ? " none found" : names.toString()));
        synchronized (vendorServices) {
            out("the maker's speech service (" + VENDOR_SERVICE + "): "
                    + (vendorServices.isEmpty() ? "NOT installed on this device" : "found in " + vendorServices));
        }
    }

    // ---------- ordinary Android recordings ----------

    static void recordings(Context app) {
        if (!hasMic(app)) {
            recordingSkipped = true;
            out("recordings skipped: the microphone permission isn't allowed yet (they run once it is)");
            return;
        }
        int[] sources = {
                MediaRecorder.AudioSource.DEFAULT, MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.UNPROCESSED,
        };
        out("trying a short recording from each audio source (what the WebView uses is close to VOICE_COMMUNICATION / MIC):");
        for (int source : sources) {
            String r = record(source, 16000, 1, false, null);
            if (r.startsWith("FAILED")) r = r + " | at 48000 Hz: " + record(source, 48000, 1, false, null);
            out("  " + sourceName(source) + ": " + r);
        }
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        AudioDeviceInfo[] inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
        if (inputs.length > 0) out("trying each input device directly:");
        for (AudioDeviceInfo d : inputs) {
            out("  #" + d.getId() + " " + typeName(d.getType()) + " mono 16 kHz: " + record(MediaRecorder.AudioSource.MIC, 16000, 1, false, d));
            int most = 0;
            for (int c : d.getChannelCounts()) most = Math.max(most, c);
            if (most > 2) {
                int rate = d.getSampleRates().length > 0 ? d.getSampleRates()[0] : 16000;
                out("  #" + d.getId() + " all " + most + " channels at " + rate + " Hz: "
                        + record(MediaRecorder.AudioSource.MIC, rate, most, true, d));
            }
        }
    }

    /** Records about RECORD_MS of audio and describes what happened; the audio itself is dropped. */
    static String record(int source, int rate, int channels, boolean indexMask, AudioDeviceInfo device) {
        AudioRecord r = null;
        try {
            AudioFormat.Builder fmt = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate);
            if (indexMask) fmt.setChannelIndexMask((1 << channels) - 1);
            else fmt.setChannelMask(channels == 1 ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO);
            int min = indexMask ? 0 : AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int size = Math.max(min, rate * channels * 2 / 5);
            r = new AudioRecord.Builder().setAudioSource(source).setAudioFormat(fmt.build()).setBufferSizeInBytes(size).build();
            if (r.getState() != AudioRecord.STATE_INITIALIZED) return "FAILED: Android couldn't open it (state " + r.getState() + ")";
            if (device != null) r.setPreferredDevice(device);
            r.startRecording();
            if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) return "FAILED: opened but didn't start recording";
            short[] buf = new short[rate * channels / 10];
            long end = SystemClock.elapsedRealtime() + RECORD_MS, samples = 0;
            double sum = 0;
            int peak = 0, errors = 0, zeros = 0;
            while (SystemClock.elapsedRealtime() < end) {
                int n = r.read(buf, 0, buf.length);
                if (n < 0) { errors++; if (errors > 3) break; continue; }
                for (int i = 0; i < n; i++) {
                    int v = buf[i];
                    sum += (double) v * v;
                    peak = Math.max(peak, Math.abs(v));
                    if (v == 0) zeros++;
                }
                samples += n;
            }
            AudioDeviceInfo routed = Build.VERSION.SDK_INT >= 24 ? r.getRoutedDevice() : null;
            String level = samples == 0 ? "no samples" : level(Math.sqrt(sum / samples), peak)
                    + (zeros == samples ? " -- ALL SILENCE (zeros)" : "");
            return "recorded " + samples + " samples (" + (errors > 0 ? errors + " read errors, " : "") + level + ") from "
                    + (routed == null ? "?" : "#" + routed.getId() + " " + typeName(routed.getType()) + " \"" + routed.getProductName() + "\"");
        } catch (Throwable e) {
            return "FAILED: " + e;
        } finally {
            if (r != null) {
                try { r.stop(); } catch (Throwable ignored) { }
                r.release();
            }
        }
    }

    static String level(double rms, int peak) {
        return String.format(Locale.US, "level %.0f dBFS, peak %.0f dBFS", db(rms), db(peak));
    }

    static double db(double v) {
        return v <= 0 ? -96 : 20 * Math.log10(v / 32768.0);
    }

    // ---------- the maker's speech service ----------

    static void vendorTap(final Context app) throws Exception {
        List<ComponentName> targets;
        synchronized (vendorServices) { targets = new ArrayList<>(vendorServices); }
        if (targets.isEmpty()) {
            out("maker's speech service: not installed, so there's no tap to try");
            return;
        }
        // Several apps may carry a copy (our own Amy host app has a disabled one); use the first that is running.
        for (ComponentName target : targets) {
            if (tapOne(app, target)) return;
        }
        out("none of the copies of the maker's speech service is running, so the audio tap wasn't tried");
    }

    /** False when this copy of the service isn't running (or can't be reached); true once it answered. */
    static boolean tapOne(final Context app, ComponentName target) throws Exception {
        final Object lock = new Object();
        final IBinder[] got = new IBinder[1];
        ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                synchronized (lock) { got[0] = service; lock.notifyAll(); }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                out("maker's speech service disconnected (" + name.flattenToShortString() + ")");
            }
        };
        // Flags 0: connect only if it is already running; this check must not start the maker's service.
        boolean ok = app.bindService(new Intent().setComponent(target), conn, 0);
        out("maker's speech service " + target.flattenToShortString() + ": bind " + (ok ? "accepted" : "REFUSED"));
        if (!ok) { unbind(app, conn); return false; }
        IBinder binder;
        synchronized (lock) {
            long until = SystemClock.elapsedRealtime() + 5000;
            while (got[0] == null && SystemClock.elapsedRealtime() < until) lock.wait(500);
            binder = got[0];
        }
        if (binder == null) {
            out("that copy didn't answer in 5 s: installed but not running (not started on purpose)");
            unbind(app, conn);
            return false;
        }
        String descriptor;
        try {
            descriptor = binder.getInterfaceDescriptor();
        } catch (Exception e) {
            descriptor = "? (" + e + ")";
        }
        out("maker's speech service is running; its interface is " + descriptor);
        if (!CONNECTER.equals(descriptor)) {
            out("that isn't " + CONNECTER + ", so the audio tap isn't tried");
            unbind(app, conn);
            return true;
        }

        final Tap tap = new Tap();
        MicTapService.listener = tap;
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CONNECTER);
            data.writeString(app.getPackageName());
            data.writeString(MicTapService.class.getName());
            binder.transact(TRANSACTION_BIND, data, reply, 0);
            reply.readException();
            out("asked it to send its audio to HoloMe GO (bindAslaServer); listening for " + TAP_SECONDS + " s");
        } catch (Exception e) {
            MicTapService.listener = null;
            out("bindAslaServer failed: " + e);
            unbind(app, conn);
            return true;
        } finally {
            data.recycle();
            reply.recycle();
        }
        // Wait for its first audio (up to 5 s), then log TAP_SECONDS of levels.
        long waitUntil = SystemClock.elapsedRealtime() + 5000;
        while (tap.first == 0 && SystemClock.elapsedRealtime() < waitUntil) Thread.sleep(100);
        if (tap.first == 0) {
            MicTapService.listener = null;
            out("no audio arrived in 5 s" + (MicTapService.boundAt == 0
                    ? " and it never bound to HoloMe GO's receiver" : " although it bound to HoloMe GO's receiver"));
            unbind(app, conn);
            return true;
        }
        for (int s = 1; s <= TAP_SECONDS; s++) {
            Thread.sleep(1000);
            out("  maker's audio, second " + s + ": " + tap.takeSecond());
        }
        MicTapService.listener = null;
        out(String.format(Locale.US, "AUDIO FROM THE ROBOT'S MICROPHONE ARRIVED: %d bytes in %d blocks over %.1f s (%.0f bytes/s; 32000 = mono 16-bit 16 kHz), blocks of %s bytes",
                tap.totalBytes, tap.totalChunks, (SystemClock.elapsedRealtime() - tap.first) / 1000.0,
                tap.totalBytes * 1000.0 / Math.max(1, SystemClock.elapsedRealtime() - tap.first), tap.sizes));
        out("HoloMe GO now ignores that audio (it is only counted) until the app restarts");
        unbind(app, conn);
        return true;
    }

    static void unbind(Context app, ServiceConnection conn) {
        try {
            app.unbindService(conn);
        } catch (Exception ignored) {
            // Not bound after all.
        }
    }

    /** Levels of the audio the maker's service sends, a second at a time (as 16-bit little-endian samples). */
    static final class Tap implements MicTapService.Listener {
        volatile long first;
        long totalBytes, totalChunks, secBytes, secChunks, secSamples;
        double secSum;
        int secPeak;
        final java.util.TreeSet<Integer> sizes = new java.util.TreeSet<>();

        @Override
        public synchronized void onAudio(byte[] b) {
            if (b == null) return;
            if (first == 0) first = SystemClock.elapsedRealtime();
            totalBytes += b.length;
            totalChunks++;
            secBytes += b.length;
            secChunks++;
            if (sizes.size() < 8) sizes.add(b.length);
            for (int i = 0; i + 1 < b.length; i += 2) {
                int v = (short) ((b[i] & 0xff) | (b[i + 1] << 8));
                secSum += (double) v * v;
                secPeak = Math.max(secPeak, Math.abs(v));
                secSamples++;
            }
        }

        synchronized String takeSecond() {
            String s = secBytes + " bytes in " + secChunks + " blocks, "
                    + (secSamples == 0 ? "no samples" : level(Math.sqrt(secSum / secSamples), secPeak));
            secBytes = secChunks = secSamples = 0;
            secSum = 0;
            secPeak = 0;
            return s;
        }
    }
}
